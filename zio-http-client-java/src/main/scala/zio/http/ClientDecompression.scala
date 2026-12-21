package zio.http

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream

/**
 * Client-local response-decompression glue for the JVM client legs.
 *
 * Owns the client policy decisions (when to advertise `Accept-Encoding`,
 * whether to decode eagerly for buffered legs or lazily for streaming bodies)
 * and a bounded streaming gzip/deflate decoder built on `java.util.zip`.
 * Nothing here depends on server compression or core helpers.
 */
private[http] object ClientDecompression {

  private val AcceptEncodingValue: String = "gzip, deflate"
  private val CopyChunkSize: Int          = 16 * 1024
  private val OutBufferSize: Int          = 8 * 1024

  private sealed trait ContentCoding
  private case object GzipCoding    extends ContentCoding
  private case object DeflateCoding extends ContentCoding

  /**
   * Adds `Accept-Encoding: gzip, deflate` when response decompression is
   * enabled and the caller has not already set an `Accept-Encoding` header
   * (explicit caller values are never overridden). `Disabled` is a no-op.
   */
  def withAcceptEncoding(request: Request, config: ClientConfig): Request =
    config.responseDecompression match {
      case ResponseDecompression.Disabled              => request
      case _ if request.headers.has("accept-encoding") => request
      case _                                           => request.addHeader("accept-encoding", AcceptEncodingValue)
    }

  /**
   * Decodes a final response lazily for streaming legs
   * ([[PooledLoomH2Client]]). `HEAD`, disabled, absent/`identity`, 1xx/204/304
   * and known-empty responses are left untouched.
   */
  def decodeFinal(request: Request, response: Response, config: ClientConfig): Response =
    config.responseDecompression match {
      case ResponseDecompression.Disabled     => response
      case _ if request.method == Method.HEAD => response
      case policy                             =>
        prepare(response, policy, config.maxResponseBodySize) match {
          case Left(unchanged)      => unchanged
          case Right((coding, cap)) =>
            val decompressed = decompressStream(
              response.body.stream,
              coding,
              cap,
              ResponseBodyTooLarge.apply,
              detail => new IOException("Malformed compressed response body: " + detail),
            )
            response.copy(
              body = Body.fromStream(decompressed, response.body.contentType),
              headers = response.headers.remove("content-encoding").remove("content-length"),
            )
        }
    }

  /**
   * Decodes a final response eagerly for buffered legs ([[JavaH2Client]] and
   * [[LoomH2ClientDriver]] / [[H2WireClient]]). The decoded output is bounded
   * by the effective cap, so a zip bomb cannot allocate past it, and corrupt or
   * truncated compressed input throws [[IOException]] from `send`.
   */
  def decodeBuffered(request: Request, response: Response, config: ClientConfig): Response =
    config.responseDecompression match {
      case ResponseDecompression.Disabled     => response
      case _ if request.method == Method.HEAD => response
      case policy                             =>
        prepare(response, policy, config.maxResponseBodySize) match {
          case Left(unchanged)      => unchanged
          case Right((coding, cap)) =>
            val decoded = decompressBytes(response.body.toArray, coding, cap)
            response.copy(
              body = Body.fromArray(decoded, response.body.contentType),
              headers = response.headers.remove("content-encoding").remove("content-length"),
            )
        }
    }

  /**
   * Shared eligibility check. Returns `Left(response)` when the response must
   * stay untouched, `Right((coding, effectiveCap))` when it should be decoded,
   * or throws for an unsupported encoding under `Strict`.
   */
  private def prepare(
    response: Response,
    policy: ResponseDecompression,
    maxResponseBodySize: Long,
  ): Either[Response, (ContentCoding, Long)] = {
    val status = response.status.code
    if ((status >= 100 && status < 200) || status == 204 || status == 304 || response.body.isEmpty)
      Left(response)
    else {
      val rawValue = response.headers.rawGetAll("content-encoding").toList.mkString(",").trim
      val tokens   = rawValue
        .split(",")
        .toList
        .map(_.trim.toLowerCase(Locale.ROOT))
        .filter(_.nonEmpty)
      val codings  = tokens.filterNot(_ == "identity")

      if (tokens.isEmpty || codings.isEmpty) Left(response)
      else
        decodeCoding(codings) match {
          case Some(coding) =>
            val policyCap = policy match {
              case ResponseDecompression.Strict(max)    => max
              case ResponseDecompression.NonStrict(max) => max
              case ResponseDecompression.Disabled       => 0L
            }
            // Never let a decompression policy relax the configured response cap.
            Right((coding, math.min(policyCap, maxResponseBodySize)))
          case None         =>
            policy match {
              case _: ResponseDecompression.Strict =>
                throw new IOException(s"Unsupported Content-Encoding: $rawValue")
              case _                               => Left(response)
            }
        }
    }
  }

  private def decodeCoding(codings: List[String]): Option[ContentCoding] =
    codings match {
      case single :: Nil if single == "gzip" || single == "x-gzip" => Some(GzipCoding)
      case "deflate" :: Nil                                        => Some(DeflateCoding)
      case _                                                       => None
    }

  private def decompressBytes(
    bytes: Array[Byte],
    coding: ContentCoding,
    maxDecompressedSize: Long,
  ): Array[Byte] = {
    val transformer = new DecompressingTransformer(
      coding,
      maxDecompressedSize,
      ResponseBodyTooLarge.apply,
      detail => new IOException("Malformed compressed response body: " + detail),
    )
    val out         = new ByteArrayOutputStream(math.min(math.max(bytes.length, 64), 64 * 1024))
    try {
      var offset = 0
      while (offset < bytes.length) {
        val length  = math.min(CopyChunkSize, bytes.length - offset)
        val decoded = transformer.feed(Chunk.fromArray(java.util.Arrays.copyOfRange(bytes, offset, offset + length)))
        if (decoded.nonEmpty) {
          val piece = decoded.toArray
          out.write(piece, 0, piece.length)
        }
        offset += length
      }
      val tail   = transformer.finish()
      if (tail.nonEmpty) {
        val piece = tail.toArray
        out.write(piece, 0, piece.length)
      }
      out.toByteArray
    } finally transformer.end()
  }

  private def decompressStream(
    stream: Stream[Nothing, Byte],
    coding: ContentCoding,
    maxDecompressedSize: Long,
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
  ): Stream[Nothing, Byte] =
    Stream.suspend {
      val transformer = new DecompressingTransformer(coding, maxDecompressedSize, onTooLarge, onMalformed)
      val chunks      = stream.chunked(CopyChunkSize).mapAccum(())((_, chunk) => ((), transformer.feed(chunk)))
      val withTail    = chunks.concat(Stream.suspend(Stream.fromChunk(Chunk.single(transformer.finish()))))
      withTail.flatMap((chunk: Chunk[Byte]) => Stream.fromChunk(chunk)).ensuring(transformer.end())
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

  /**
   * Streaming decoder for one gzip/x-gzip or deflate response body. Input is
   * fed in bounded chunks; output is emitted incrementally and capped at
   * `maxDecompressedSize`. Corrupt/truncated input and trailing bytes after the
   * stream ends fail through `onMalformed`; crossing the cap fails through
   * `onTooLarge` before buffering past the cap.
   */
  private final class DecompressingTransformer(
    coding: ContentCoding,
    maxDecompressedSize: Long,
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
  ) {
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
            throw onTooLarge(maxDecompressedSize)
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
      val need = 8 - trailerLen
      val take = math.min(length, need)
      if (take > 0) {
        System.arraycopy(bytes, offset, trailerBuf, trailerLen, take)
        trailerLen += take
      }
      if (trailerLen == 8) {
        validateTrailer()
        trailerComplete = true
        streamEnded = true
      }
      if (take < length) throw malformed("Trailing data after gzip stream")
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

    private def malformed(detail: String): Throwable =
      onMalformed(detail)
  }
}
