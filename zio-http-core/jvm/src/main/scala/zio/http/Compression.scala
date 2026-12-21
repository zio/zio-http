/*
 * Copyright 2026 the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package zio.http

import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.{CRC32, DataFormatException, Deflater, Inflater}

import zio.blocks.chunk.Chunk
import zio.blocks.mediatype.MediaType
import zio.blocks.streams.Stream
import zio.http.ResultType._

/**
 * JVM response compression middleware and request decompression seam.
 *
 * Compression and decompression are streaming pull transformations over
 * `zio.blocks.streams.Stream`: input is processed in bounded chunks and output
 * is emitted incrementally, so large bodies are not buffered in full.
 */
object Compression {

  private val CopyChunkSize: Int = 16 * 1024
  private val OutBufferSize: Int = 8 * 1024

  private sealed trait ContentCoding {
    def name: String
    def header: Header.ContentEncoding
  }

  private case object GzipCoding extends ContentCoding {
    val name: String                   = "gzip"
    val header: Header.ContentEncoding = Header.ContentEncoding.GZip
  }

  private case object DeflateCoding extends ContentCoding {
    val name: String                   = "deflate"
    val header: Header.ContentEncoding = Header.ContentEncoding.Deflate
  }

  /**
   * Response compression middleware. Reads `Accept-Encoding` with q-value
   * precedence (gzip preferred on ties), compresses eligible responses, sets
   * `Content-Encoding` and `Vary: Accept-Encoding`, removes any stale
   * `Content-Length`, and leaves the body length unknown for chunked framing.
   *
   * Skips HEAD requests, 1xx/204/206/304 statuses, responses that already carry
   * `Content-Encoding`, any response with `Content-Range`, responses marked
   * `Cache-Control: no-transform`, empty or below-threshold bodies, and
   * excluded media types (`text/event-stream` always). `Accept-Ranges` alone is
   * only a capability advertisement and does not make a full response
   * incompressible.
   *
   * Every eligible response receives `Vary: Accept-Encoding`, even when the
   * current request omits `Accept-Encoding` or negotiates identity, because a
   * cache must still key other representations separately; existing `Vary`
   * values are preserved and duplicates avoided. When a body is actually
   * transformed, a strong `ETag` is weakened (`W/` prefix) so it remains a
   * valid validator for the compressed variant; weak ETags are left unchanged.
   */
  def middleware(
    config: ResponseCompressionConfig = ResponseCompressionConfig.default,
  ): Middleware[Any, Any] =
    new Middleware[Any, Any] {
      def apply(routes: Routes[Any]): Routes[Any] =
        Routes.fromIterable(routes.routes.toList.map { route =>
          val next    = route.handler
          val wrapped = Handler.extracted[Any, Any] { (req, ctx, vars, scope) =>
            foldResult(next.handle(req, ctx, vars, scope))(
              response => responseAsResult(compressResponse(req, response, config)),
              halt => haltAsResult(halt),
            )
          }
          route.withHandler(wrapped)
        })
    }

  /**
   * Decompresses a request body when its `Content-Encoding` is `gzip` or
   * `deflate`.
   *
   * Returns a copy of `request` with the decompressed lazy body, without the
   * `content-encoding` and `content-length` headers; the body content type and
   * all other headers are preserved. The returned body enforces the policy's
   * `maxDecompressedSize` on output bytes and fails with
   * [[RequestBodyException.TooLarge]] or [[RequestBodyException.Malformed]]
   * while being consumed. This overload applies only the policy cap; server
   * dispatch uses the bounded overload so connector and route body limits also
   * bound decompressed output.
   *
   * An unknown `Content-Encoding` is rejected with `415 Unsupported Media Type`
   * by [[RequestDecompression.Strict]] and passed through unchanged by
   * [[RequestDecompression.NonStrict]]. [[RequestDecompression.Disabled]] and
   * absent/`identity` encodings return `request` unchanged.
   */
  def decompressRequest(request: Request, config: RequestDecompression): Request | Response =
    decompressRequest(request, config, Long.MaxValue)

  /**
   * Decompresses a request body when its `Content-Encoding` is `gzip` or
   * `deflate`, bounding decompressed output by both the policy's
   * `maxDecompressedSize` and `maxDecompressedBytes`.
   *
   * The effective cap is `min(policy.maxDecompressedSize,
   * maxDecompressedBytes)`: when server dispatch supplies the connector / route
   * body limit, an operator's body-size limit still bounds decompressed bytes
   * rather than only the compressed wire payload. Exceeding the effective cap
   * fails with [[RequestBodyException.TooLarge]] carrying that effective limit.
   * `maxDecompressedBytes` must be non-negative.
   *
   * An unknown `Content-Encoding` is rejected with `415 Unsupported Media Type`
   * by [[RequestDecompression.Strict]] and passed through unchanged by
   * [[RequestDecompression.NonStrict]]. [[RequestDecompression.Disabled]] and
   * absent/`identity` encodings return `request` unchanged.
   */
  def decompressRequest(
    request: Request,
    config: RequestDecompression,
    maxDecompressedBytes: Long,
  ): Request | Response = {
    require(maxDecompressedBytes >= 0L, s"maxDecompressedBytes must be non-negative, got $maxDecompressedBytes")
    config match {
      case RequestDecompression.Disabled => request
      case _                             =>
        val rawValue = request.headers.rawGetAll("content-encoding").toList.mkString(",").trim
        val tokens   = rawValue
          .split(",")
          .toList
          .map(_.trim.toLowerCase(Locale.ROOT))
          .filter(_.nonEmpty)
        val codings  = tokens.filterNot(_ == "identity")

        if (tokens.isEmpty || codings.isEmpty) request
        else
          decodeCoding(codings) match {
            case Some(coding) =>
              val policyMax    = config match {
                case RequestDecompression.Strict(max)    => max
                case RequestDecompression.NonStrict(max) => max
                case RequestDecompression.Disabled       => 0L
              }
              val maxSize      = math.min(policyMax, maxDecompressedBytes)
              val decompressed = decompressStream(request.body.stream, coding, maxSize)
              val newBody      = Body.fromStream(decompressed, request.body.contentType)
              request.copy(
                body = newBody,
                headers = request.headers.remove("content-encoding").remove("content-length"),
              )
            case None         =>
              config match {
                case _: RequestDecompression.Strict =>
                  Response.text(Status.UnsupportedMediaType, s"Unsupported Content-Encoding: $rawValue")
                case _                              => request
              }
          }
    }
  }

  private[http] def compressResponse(
    request: Request,
    response: Response,
    config: ResponseCompressionConfig,
  ): Response =
    if (!isCompressible(request, response, config)) response
    else {
      // Any eligible response varies on Accept-Encoding, even when this
      // request negotiated identity / sent no Accept-Encoding: the response is
      // still compressible for other requests and caches key on Vary.
      val headers = addVaryAcceptEncoding(response.headers)
      selectEncoding(request) match {
        case None         => response.copy(headers = headers)
        case Some(coding) =>
          val original   = response.body
          val compressed = BodyForwarding.track(
            Body.fromStream(compressStream(original.stream, coding, config.level), original.contentType),
            original,
          )
          // Transforming the representation invalidates a strong validator:
          // weaken it so it stays a valid weak ETag for the compressed variant.
          val outHeaders = weakenStrongEtag(
            headers.remove(Header.ContentLength.name).set(coding.header),
          )
          response.copy(headers = outHeaders, body = compressed)
      }
    }

  private def isCompressible(
    request: Request,
    response: Response,
    config: ResponseCompressionConfig,
  ): Boolean = {
    val status = response.status.code
    if (request.method == Method.HEAD) false
    else if ((status >= 100 && status < 200) || status == 204 || status == 206 || status == 304) false
    else if (response.headers.has(Header.ContentEncoding.name)) false
    else if (response.headers.has("content-range")) false
    else if (hasNoTransform(response.headers)) false
    else {
      val body = response.body
      if (body.isEmpty) false
      else if (body.length.toOption.exists(_ < config.minBodyBytes)) false
      else mediaTypeAllowed(response.contentType.mediaType, config.mimeTypes)
    }
  }

  private def hasNoTransform(headers: Headers): Boolean =
    headers
      .rawGetAll("cache-control")
      .toList
      .exists(_.split(",").exists { raw =>
        val directive = raw.trim.toLowerCase(Locale.ROOT)
        val eq        = directive.indexOf('=')
        val name      = if (eq >= 0) directive.substring(0, eq).trim else directive
        name == "no-transform"
      })

  private def weakenStrongEtag(headers: Headers): Headers =
    headers.rawGet("etag").toOption match {
      case Some(value) if value.nonEmpty && !value.startsWith("W/") && !value.startsWith("w/") =>
        headers.set("etag", "W/" + value)
      case _                                                                                   =>
        headers
    }

  private val DefaultExcludedMainTypes       = Set("image", "audio", "video", "font")
  private val DefaultExcludedCompressedTypes = Set(
    "application/zip",
    "application/gzip",
    "application/x-gzip",
    "application/x-bzip2",
    "application/x-brotli",
    "application/br",
    "application/zstd",
    "application/x-zstd",
    "application/x-xz",
    "application/x-7z-compressed",
    "application/x-rar-compressed",
    "application/vnd.rar",
    "application/pdf",
  )

  private def mediaTypeAllowed(mediaType: MediaType, mimeTypes: Option[Set[String]]): Boolean = {
    val full = mediaType.fullType.toLowerCase(Locale.ROOT)
    if (full == "text/event-stream") false
    else
      mimeTypes match {
        case Some(patterns) => patterns.exists(matchesMimePattern(_, full))
        case None           =>
          val main = mediaType.mainType.toLowerCase(Locale.ROOT)
          !DefaultExcludedMainTypes.contains(main) && !DefaultExcludedCompressedTypes.contains(full)
      }
  }

  private def matchesMimePattern(pattern: String, fullType: String): Boolean = {
    val raw        = pattern.trim.toLowerCase(Locale.ROOT)
    val semi       = raw.indexOf(';')
    val normalized = if (semi >= 0) raw.substring(0, semi).trim else raw
    if (normalized == "*" || normalized == "*/*") true
    else if (normalized.endsWith("/*")) fullType.startsWith(normalized.substring(0, normalized.length - 1))
    else normalized == fullType
  }

  private def selectEncoding(request: Request): Option[ContentCoding] = {
    val values = request.headers.rawGetAll(Header.AcceptEncoding.name).toList
    if (values.isEmpty) return None

    val explicit                 = scala.collection.mutable.HashMap.empty[String, Double]
    var wildcard: Option[Double] = None

    values.foreach { value =>
      value.split(",").foreach { rawPart =>
        val part = rawPart.trim
        if (part.nonEmpty) {
          val pieces = part.split(";").toList.map(_.trim).filter(_.nonEmpty)
          if (pieces.nonEmpty) {
            val token = pieces.head.toLowerCase(Locale.ROOT)
            var q     = 1.0
            pieces.tail.foreach { param =>
              val eq = param.indexOf('=')
              if (eq >= 0 && param.substring(0, eq).trim.equalsIgnoreCase("q")) {
                val rawQ = param.substring(eq + 1).trim
                try {
                  val parsed = rawQ.toDouble
                  if (!parsed.isNaN) q = math.max(0.0, math.min(1.0, parsed))
                } catch {
                  case _: NumberFormatException => ()
                }
              }
            }
            if (token == "*") wildcard = Some(wildcard.fold(q)(existing => math.max(existing, q)))
            else explicit.update(token, explicit.get(token).fold(q)(existing => math.max(existing, q)))
          }
        }
      }
    }

    def quality(token: String): Double = explicit.getOrElse(token, wildcard.getOrElse(0.0))

    val gzipQ    = math.max(quality("gzip"), quality("x-gzip"))
    val deflateQ = quality("deflate")
    if (gzipQ <= 0.0 && deflateQ <= 0.0) None
    else if (gzipQ >= deflateQ) Some(GzipCoding)
    else Some(DeflateCoding)
  }

  private def decodeCoding(codings: List[String]): Option[ContentCoding] =
    codings match {
      case single :: Nil if single == "gzip" || single == "x-gzip" => Some(GzipCoding)
      case "deflate" :: Nil                                        => Some(DeflateCoding)
      case _                                                       => None
    }

  private def addVaryAcceptEncoding(headers: Headers): Headers = {
    val existing = headers
      .rawGetAll(Header.Vary.name)
      .toList
      .flatMap(_.split(",").toList.map(_.trim).filter(_.nonEmpty))
    if (existing.exists(v => v == "*" || v.equalsIgnoreCase("accept-encoding"))) headers
    else {
      val names = existing :+ "Accept-Encoding"
      headers.remove(Header.Vary.name).add(Header.Vary(names.head, names.tail *))
    }
  }

  private def compressStream(
    stream: Stream[Nothing, Byte],
    coding: ContentCoding,
    level: Int,
  ): Stream[Nothing, Byte] =
    Stream.suspend {
      val transformer = new CompressingTransformer(coding, level)
      transformChunks(stream, transformer.feed, () => transformer.finish(), () => transformer.end())
    }

  private def decompressStream(
    stream: Stream[Nothing, Byte],
    coding: ContentCoding,
    maxDecompressedSize: Long,
  ): Stream[Nothing, Byte] =
    Stream.suspend {
      val transformer = new DecompressingTransformer(coding, maxDecompressedSize)
      transformChunks(stream, transformer.feed, () => transformer.finish(), () => transformer.end())
    }

  private def transformChunks(
    stream: Stream[Nothing, Byte],
    feed: Chunk[Byte] => Chunk[Byte],
    finish: () => Chunk[Byte],
    end: () => Unit,
  ): Stream[Nothing, Byte] = {
    val chunks: Stream[Nothing, Chunk[Byte]]   =
      stream.chunked(CopyChunkSize).mapAccum(())((_, chunk) => ((), feed(chunk)))
    val withTail: Stream[Nothing, Chunk[Byte]] =
      chunks.concat(Stream.suspend(Stream.fromChunk(Chunk.single(finish()))))
    withTail.flatMap((chunk: Chunk[Byte]) => Stream.fromChunk(chunk)).ensuring(end())
  }

  private final class CompressingTransformer(coding: ContentCoding, level: Int) {
    private val isGzip        = coding == GzipCoding
    private val deflater      = new Deflater(level, isGzip)
    private val crc           = if (isGzip) new CRC32 else null
    private val outBuf        = new Array[Byte](OutBufferSize)
    private var totalIn: Long = 0L
    private var headerWritten = false
    private var ended         = false

    private val gzipHeader: Array[Byte] =
      Array[Byte](0x1f, 0x8b.toByte, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff.toByte)

    def feed(chunk: Chunk[Byte]): Chunk[Byte] =
      if (chunk.isEmpty) Chunk.empty
      else {
        val out   = new ByteArrayOutputStream(math.max(64, chunk.length + 64))
        writeGzipHeader(out)
        val bytes = chunk.toArray
        if (isGzip) {
          crc.update(bytes)
          totalIn += bytes.length.toLong
        }
        deflater.setInput(bytes)
        drain(out)
        Chunk.fromArray(out.toByteArray)
      }

    def finish(): Chunk[Byte] = {
      val out = new ByteArrayOutputStream(64)
      writeGzipHeader(out)
      deflater.finish()
      while (!deflater.finished()) {
        val n = deflater.deflate(outBuf, 0, outBuf.length, Deflater.NO_FLUSH)
        if (n > 0) out.write(outBuf, 0, n)
        else if (!deflater.finished()) throw new IllegalStateException("Deflater made no progress while finishing")
      }
      if (isGzip) {
        writeIntLE(out, crc.getValue.toInt)
        writeIntLE(out, totalIn.toInt)
      }
      Chunk.fromArray(out.toByteArray)
    }

    def end(): Unit =
      if (!ended) {
        ended = true
        deflater.end()
      }

    private def writeGzipHeader(out: ByteArrayOutputStream): Unit =
      if (isGzip && !headerWritten) {
        headerWritten = true
        out.write(gzipHeader)
      }

    private def drain(out: ByteArrayOutputStream): Unit = {
      var continue = true
      while (continue && !deflater.needsInput()) {
        val n = deflater.deflate(outBuf, 0, outBuf.length, Deflater.NO_FLUSH)
        if (n > 0) out.write(outBuf, 0, n)
        else if (deflater.finished() || deflater.needsInput()) continue = false
        else throw new IllegalStateException("Deflater made no progress")
      }
    }

    private def writeIntLE(out: ByteArrayOutputStream, value: Int): Unit = {
      out.write(value & 0xff)
      out.write((value >>> 8) & 0xff)
      out.write((value >>> 16) & 0xff)
      out.write((value >>> 24) & 0xff)
    }
  }

  private final val GzipFixed      = 0
  private final val GzipExtraLenLo = 1
  private final val GzipExtraLenHi = 2
  private final val GzipExtra      = 3
  private final val GzipName       = 4
  private final val GzipComment    = 5
  private final val GzipHeaderCrc1 = 6
  private final val GzipHeaderCrc2 = 7
  private final val GzipDone       = 8

  private final class DecompressingTransformer(coding: ContentCoding, maxDecompressedSize: Long) {
    private val isGzip         = coding == GzipCoding
    private val inflater       = new Inflater(isGzip)
    private val crc            = if (isGzip) new CRC32 else null
    private val outBuf         = new Array[Byte](OutBufferSize)
    private var totalOut: Long = 0L
    private var ended          = false
    private var streamEnded    = false

    private var headerDone: Boolean = !isGzip
    private var headerState: Int    = GzipFixed
    private var headerPos: Int      = 0
    private var headerFlags: Int    = 0
    private var extraLow: Int       = 0
    private var extraRemaining: Int = 0
    private val trailerBuf          = new Array[Byte](8)
    private var trailerLen: Int     = 0
    private var trailerComplete     = false

    def feed(chunk: Chunk[Byte]): Chunk[Byte] = {
      if (chunk.isEmpty) return Chunk.empty
      if (streamEnded) throw malformed("Trailing data after compressed stream")

      val out   = new ByteArrayOutputStream(64)
      val bytes = chunk.toArray
      var off   = 0
      if (!headerDone) {
        off = parseGzipHeader(bytes, 0)
        if (!headerDone) return Chunk.empty
      }
      if (off < bytes.length) processPayload(bytes, off, bytes.length - off, out)
      Chunk.fromArray(out.toByteArray)
    }

    def finish(): Chunk[Byte] = {
      if (isGzip) {
        if (!headerDone) throw malformed("Truncated gzip header")
        if (!inflater.finished()) throw malformed("Truncated gzip stream")
        if (!trailerComplete) throw malformed("Truncated gzip trailer")
      } else if (!inflater.finished()) throw malformed("Truncated deflate stream")
      Chunk.empty
    }

    def end(): Unit =
      if (!ended) {
        ended = true
        inflater.end()
      }

    private def parseGzipHeader(bytes: Array[Byte], start: Int): Int = {
      var i = start
      while (i < bytes.length && !headerDone) {
        val b = bytes(i) & 0xff
        headerState match {
          case GzipFixed      =>
            headerPos match {
              case 0 => if (b != 0x1f) throw malformed("Invalid gzip header magic")
              case 1 => if (b != 0x8b) throw malformed("Invalid gzip header magic")
              case 2 => if (b != 0x08) throw malformed(s"Unsupported gzip compression method: $b")
              case 3 =>
                headerFlags = b
                if ((b & 0xe0) != 0) throw malformed("Reserved gzip header flags are set")
              case _ => ()
            }
            headerPos += 1
            if (headerPos == 10) headerState = afterFixedHeader()
          case GzipExtraLenLo =>
            extraLow = b
            headerState = GzipExtraLenHi
          case GzipExtraLenHi =>
            extraRemaining = extraLow | (b << 8)
            headerState = if (extraRemaining > 0) GzipExtra else afterExtra()
          case GzipExtra      =>
            extraRemaining -= 1
            if (extraRemaining == 0) headerState = afterExtra()
          case GzipName       =>
            if (b == 0) headerState = afterName()
          case GzipComment    =>
            if (b == 0) headerState = afterComment()
          case GzipHeaderCrc1 => headerState = GzipHeaderCrc2
          case GzipHeaderCrc2 =>
            headerDone = true
            headerState = GzipDone
          case _              => ()
        }
        i += 1
      }
      i
    }

    private def afterFixedHeader(): Int =
      if ((headerFlags & 0x04) != 0) GzipExtraLenLo else afterExtra()

    private def afterExtra(): Int =
      if ((headerFlags & 0x08) != 0) GzipName else afterName()

    private def afterName(): Int =
      if ((headerFlags & 0x10) != 0) GzipComment else afterComment()

    private def afterComment(): Int =
      if ((headerFlags & 0x02) != 0) GzipHeaderCrc1
      else {
        headerDone = true
        GzipDone
      }

    private def processPayload(
      bytes: Array[Byte],
      offset: Int,
      length: Int,
      out: ByteArrayOutputStream,
    ): Unit = {
      if (length <= 0) return
      if (isGzip && inflater.finished()) {
        collectTrailer(bytes, offset, length)
        return
      }
      if (!isGzip && inflater.finished()) throw malformed("Trailing data after deflate stream")

      inflater.setInput(bytes, offset, length)
      var more = true
      while (more) {
        val n =
          try inflater.inflate(outBuf)
          catch {
            case error: DataFormatException =>
              throw malformed(Option(error.getMessage).getOrElse("invalid compressed data"))
          }
        if (n > 0) {
          if (totalOut > maxDecompressedSize - n.toLong)
            throw RequestBodyException.TooLarge(maxDecompressedSize)
          out.write(outBuf, 0, n)
          totalOut += n.toLong
          if (isGzip) crc.update(outBuf, 0, n)
        } else if (inflater.finished()) {
          val remaining      = inflater.getRemaining
          val remainingStart = offset + (length - remaining)
          if (isGzip) {
            if (remaining > 0) collectTrailer(bytes, remainingStart, remaining)
          } else {
            if (remaining > 0) throw malformed("Trailing data after deflate stream")
            streamEnded = true
          }
          more = false
        } else if (inflater.needsInput()) {
          more = false
        } else if (inflater.needsDictionary()) {
          throw malformed("Compressed stream requires a preset dictionary")
        } else {
          throw malformed("Compressed stream stalled")
        }
      }
    }

    private def collectTrailer(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      if (trailerComplete) {
        if (length > 0) throw malformed("Trailing data after gzip stream")
        return
      }
      val need     = 8 - trailerLen
      val take     = math.min(length, need)
      if (take > 0) {
        System.arraycopy(bytes, offset, trailerBuf, trailerLen, take)
        trailerLen += take
      }
      val consumed = take
      if (trailerLen == 8) {
        validateTrailer()
        trailerComplete = true
        streamEnded = true
      }
      if (consumed < length) throw malformed("Trailing data after gzip stream")
    }

    private def validateTrailer(): Unit = {
      val expectedCrc  = readIntLE(trailerBuf, 0).toLong & 0xffffffffL
      val expectedSize = readIntLE(trailerBuf, 4).toLong & 0xffffffffL
      if (expectedCrc != crc.getValue) throw malformed("Gzip CRC mismatch")
      if (expectedSize != (totalOut & 0xffffffffL)) throw malformed("Gzip size mismatch")
    }

    private def readIntLE(bytes: Array[Byte], offset: Int): Int =
      (bytes(offset) & 0xff) |
        ((bytes(offset + 1) & 0xff) << 8) |
        ((bytes(offset + 2) & 0xff) << 16) |
        ((bytes(offset + 3) & 0xff) << 24)

    private def malformed(detail: String): RequestBodyException.Malformed =
      RequestBodyException.Malformed(detail)
  }
}
