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

import zio.blocks.schema.Schema

/**
 * Configuration for response body compression middleware.
 *
 * @param level
 *   Deflate compression level, from `0` (no compression) to `9` (best
 *   compression). Defaults to `6`.
 * @param minBodyBytes
 *   Minimum declared body length to compress. A body with a known length below
 *   this threshold is left unchanged; an unknown-length body is compressed.
 *   Defaults to `1024`.
 * @param mimeTypes
 *   Optional media-type patterns eligible for compression. An entry can be an
 *   exact type such as `application/json` or a wildcard pattern that ends in a
 *   subtype wildcard (for example a `text` main type with `*` as its subtype,
 *   or a full wildcard). Matching is case-insensitive and ignores parameters.
 *   When `None`, the default exclusion policy is used (images, audio, video,
 *   fonts, and already-compressed formats are skipped). When `Some`, only
 *   matching media types are compressed. `text/event-stream` is always skipped.
 *   Partial responses (206 / `Content-Range`), `Cache-Control: no-transform`,
 *   and responses that already carry `Content-Encoding` are always skipped.
 *   Every eligible response gets `Vary: Accept-Encoding` whether or not the
 *   request negotiates a coding, and a transformed response's strong `ETag` is
 *   weakened (`W/`).
 */
final case class ResponseCompressionConfig(
  level: Int = 6,
  minBodyBytes: Long = 1024L,
  mimeTypes: Option[Set[String]] = None,
) {
  if (level < 0 || level > 9)
    throw new IllegalArgumentException(s"ResponseCompressionConfig.level must be in [0, 9], got $level")
  if (minBodyBytes < 0L)
    throw new IllegalArgumentException(
      s"ResponseCompressionConfig.minBodyBytes must be non-negative, got $minBodyBytes",
    )
}

object ResponseCompressionConfig {

  /**
   * Default configuration: level `6`, threshold `1024` bytes, default media
   * exclusions.
   */
  val default: ResponseCompressionConfig = ResponseCompressionConfig()

  implicit val schema: Schema[ResponseCompressionConfig] = Schema.derived[ResponseCompressionConfig]
}

/**
 * Request-body decompression policy.
 *
 * `Disabled` leaves request bodies untouched. `Strict` and `NonStrict` decode
 * `gzip` and `deflate` request bodies, enforce an output-size cap (measured in
 * decompressed bytes) to bound zip bombs, and differ only in how an unknown
 * `Content-Encoding` is handled: `Strict` rejects it, while `NonStrict` passes
 * the request through unchanged.
 *
 * On the server path the effective decompressed cap is
 * `min(maxDecompressedSize, Connector.maxRequestBodySize, Route.bodyLimit)`:
 * the policy selects explicit decompression semantics, while operator body
 * limits still bound decompressed output (a route limit can narrow but never
 * raise the connector cap). Calling [[Compression.decompressRequest]] directly
 * with its two-argument form applies only `maxDecompressedSize`. Trailing data
 * after a complete compressed stream or after a gzip stream is rejected as
 * malformed.
 */
sealed trait RequestDecompression

object RequestDecompression {

  /** Default decompressed-output cap: 32 MiB per request. */
  val DefaultMaxDecompressedSize: Long = 32L * 1024L * 1024L

  /** Leave request bodies untouched. */
  case object Disabled extends RequestDecompression

  /** Decode supported encodings and reject an unknown `Content-Encoding`. */
  final case class Strict(maxDecompressedSize: Long = DefaultMaxDecompressedSize) extends RequestDecompression {
    if (maxDecompressedSize < 0L)
      throw new IllegalArgumentException(
        s"RequestDecompression.Strict.maxDecompressedSize must be non-negative, got $maxDecompressedSize",
      )
  }

  /**
   * Decode supported encodings and let an unknown `Content-Encoding` pass
   * through.
   */
  final case class NonStrict(maxDecompressedSize: Long = DefaultMaxDecompressedSize) extends RequestDecompression {
    if (maxDecompressedSize < 0L)
      throw new IllegalArgumentException(
        s"RequestDecompression.NonStrict.maxDecompressedSize must be non-negative, got $maxDecompressedSize",
      )
  }

  val disabled: RequestDecompression  = Disabled
  val strict: RequestDecompression    = Strict()
  val nonStrict: RequestDecompression = NonStrict()

  implicit val disabledSchema: Schema[Disabled.type] = Schema.derived[Disabled.type]
  implicit val strictSchema: Schema[Strict]          = Schema.derived[Strict]
  implicit val nonStrictSchema: Schema[NonStrict]    = Schema.derived[NonStrict]
  implicit val schema: Schema[RequestDecompression]  = Schema.derived[RequestDecompression]
}
