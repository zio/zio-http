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

import java.io.IOException
import java.util.Locale

import zio.blocks.chunk.Chunk
import zio.blocks.mediatype.MediaType
import zio.blocks.streams.Stream
import zio.http.compression.{CompressionBackend, CompressionBackendLoader, CompressionEngine, StreamCompression}

/**
 * JVM facade for the portable compression engine: response compression, request
 * decompression, and client response decoding policy.
 */
private[http] object Compression {

  private def backend: CompressionBackend = CompressionBackendLoader.selected

  private[http] def backendId: String = backend.id

  private[http] def codingAvailable(coding: Coding): Boolean = backend.supports(coding)

  private[http] def availableCodings(config: DecompressionConfig): Chunk[Coding] =
    CompressionEngine.availableCodings(backend, config)

  private[http] def acceptEncodingValue(config: DecompressionConfig): Option[String] = {
    val codings = CompressionEngine.availableCodings(backend, config)
    if (codings.isEmpty) None else Some(codings.map(_.token).mkString(", "))
  }

  private[http] def encodeStream(
    algorithm: CompressionAlgorithm,
    input: Stream[Nothing, Byte],
  ): Stream[Nothing, Byte] =
    StreamCompression.encode(backend, algorithm, input)

  private[http] def decodeStream(
    codings: Chunk[Coding],
    config: DecompressionConfig,
    cap: Long,
    input: Stream[Nothing, Byte],
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
  ): Stream[Nothing, Byte] =
    StreamCompression.decode(
      backend,
      codings,
      CompressionEngine.effectiveZstdWindowLog(config),
      cap,
      onTooLarge,
      onMalformed,
      input,
    )

  private[http] def decodeBytes(
    codings: Chunk[Coding],
    config: DecompressionConfig,
    cap: Long,
    input: Array[Byte],
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
  ): Array[Byte] =
    CompressionEngine.decodeBytes(
      backend,
      codings,
      CompressionEngine.effectiveZstdWindowLog(config),
      cap,
      input,
      onTooLarge,
      onMalformed,
    )

  private[http] def parseContentEncoding(
    rawValues: Chunk[String],
    config: DecompressionConfig,
  ): Either[String, Chunk[Coding]] =
    CompressionEngine.parseContentEncoding(rawValues, config, backend)

  private[http] def compressResponse(
    request: Request,
    response: Response,
    config: ResponseCompressionConfig,
  ): Response =
    if (!config.enabled || !isCompressible(request, response, config)) response
    else {
      val headers = addVaryAcceptEncoding(response.headers)
      CompressionEngine.selectAlgorithm(backend, config, acceptEncodingValues(request)) match {
        case None           => response.copy(headers = headers)
        case Some(selected) =>
          val original   = response.body
          val compressed = BodyForwarding.track(
            Body.fromStream(encodeStream(selected, original.stream), original.contentType),
            original,
          )
          val outHeaders = removeDigestHeaders(
            weakenStrongEtag(
              headers.remove(Header.ContentLength.name).set("content-encoding", selected.coding.token),
            ),
          )
          response.copy(headers = outHeaders, body = compressed)
      }
    }

  private[http] def decompressRequest(
    request: Request,
    config: DecompressionConfig,
    maxDecompressedBytes: Long,
  ): Request | Response = {
    require(maxDecompressedBytes >= 0L, s"maxDecompressedBytes must be non-negative, got $maxDecompressedBytes")
    if (!config.enabled) request
    else {
      val rawValues = request.headers.rawGetAll("content-encoding")
      CompressionEngine.parseContentEncoding(rawValues, config, backend) match {
        case Left(error)                       =>
          config.unknownCoding match {
            case UnknownCodingPolicy.Reject      =>
              Response.text(Status.UnsupportedMediaType, error)
            case UnknownCodingPolicy.PassThrough => request
          }
        case Right(codings) if codings.isEmpty => request
        case Right(codings)                    =>
          val cap          = math.min(config.maxDecompressedSize, maxDecompressedBytes)
          val decompressed = decodeStream(
            codings,
            config,
            cap,
            request.body.stream,
            limit => RequestBodyException.TooLarge(limit),
            detail => RequestBodyException.Malformed(detail),
          )
          request.copy(
            body = Body.fromStream(decompressed, request.body.contentType),
            headers = removeDigestHeaders(request.headers.remove("content-encoding").remove("content-length")),
          )
      }
    }
  }

  /**
   * Client-side eligibility/planning. Returns `Left(response)` when the body
   * must stay untouched, otherwise `Right((codings, cap))`. Strict/unknown
   * coding failures throw `IOException` as required by the client contract.
   */
  private[http] def clientDecodePlan(
    response: Response,
    config: DecompressionConfig,
    maxResponseBodySize: Long,
  ): Either[Response, (Chunk[Coding], Long)] = {
    val status = response.status.code
    if (
      !config.enabled || (status >= 100 && status < 200) || status == 204 || status == 206 || status == 304 ||
      response.body.isEmpty
    )
      Left(response)
    else {
      val rawValues = response.headers.rawGetAll("content-encoding")
      val rawValue  = rawValues.mkString(",").trim
      parseContentEncoding(rawValues, config) match {
        case Left(error)                       =>
          config.unknownCoding match {
            case UnknownCodingPolicy.Reject      =>
              throw new IOException("Unsupported Content-Encoding: " + (if (rawValue.nonEmpty) rawValue else error))
            case UnknownCodingPolicy.PassThrough => Left(response)
          }
        case Right(codings) if codings.isEmpty => Left(response)
        case Right(codings)                    =>
          Right((codings, math.min(config.maxDecompressedSize, maxResponseBodySize)))
      }
    }
  }

  private[http] def decodeClientBody(
    response: Response,
    codings: Chunk[Coding],
    config: DecompressionConfig,
    cap: Long,
    buffered: Boolean,
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
  ): Response = {
    val decodedBody =
      if (buffered)
        Body.fromArray(
          decodeBytes(codings, config, cap, response.body.toArray, onTooLarge, onMalformed),
          response.body.contentType,
        )
      else
        Body.fromStream(
          decodeStream(codings, config, cap, response.body.stream, onTooLarge, onMalformed),
          response.body.contentType,
        )
    response.copy(
      body = decodedBody,
      headers = removeDigestHeaders(response.headers.remove("content-encoding").remove("content-length")),
    )
  }

  private def acceptEncodingValues(request: Request): Chunk[String] =
    request.headers.rawGetAll(Header.AcceptEncoding.name)

  private def isCompressible(
    request: Request,
    response: Response,
    config: ResponseCompressionConfig,
  ): Boolean = {
    val status = response.status.code
    if (request.method == Method.HEAD) false
    else if ((status >= 100 && status < 200) || status == 204 || status == 206 || status == 304) false
    else if (response.headers.has("content-encoding")) false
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

  /**
   * Representation digests describe the wire body; drop them once the body is
   * re-encoded or decoded.
   */
  private def removeDigestHeaders(headers: Headers): Headers =
    headers
      .remove("content-md5")
      .remove("digest")
      .remove("content-digest")
      .remove("repr-digest")

  private def weakenStrongEtag(headers: Headers): Headers =
    headers.rawGet("etag").toOption match {
      case Some(value) if value.nonEmpty && !value.startsWith("W/") && !value.startsWith("w/") =>
        headers.set("etag", "W/" + value)
      case _                                                                                   => headers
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
}
