package zio.http

import zio.blocks.schema.Schema

/**
 * Client-side response-body decompression policy.
 *
 * `Disabled` (the default) preserves historical behavior: no `Accept-Encoding`
 * is added and response bodies are returned untouched. `Strict` and `NonStrict`
 * advertise `gzip, deflate` (unless the caller already set `Accept-Encoding`),
 * decode `gzip`/`x-gzip`/`deflate` response bodies with `maxDecompressedSize`
 * enforced on decompressed bytes, and differ on unknown or unsupported
 * `Content-Encoding` values: `Strict` fails with an `IOException`, while
 * `NonStrict` passes the response through unchanged.
 *
 * The effective decompressed cap is always bounded by both
 * `maxDecompressedSize` and `ClientConfig.maxResponseBodySize` (the smaller of
 * the two wins), so a policy can never relax the configured response cap.
 */
sealed trait ResponseDecompression

object ResponseDecompression {

  /**
   * Default decompressed-body cap: 16 MiB, matching
   * `ClientConfig.maxResponseBodySize`.
   */
  val DefaultMaxDecompressedSize: Long = 16L * 1024L * 1024L

  /**
   * No decompression: the client neither advertises `Accept-Encoding` nor
   * decodes response bodies. This is the default.
   */
  case object Disabled extends ResponseDecompression

  /**
   * Decode `gzip`/`x-gzip`/`deflate` response bodies up to
   * `maxDecompressedSize` decompressed bytes (further bounded by
   * `ClientConfig.maxResponseBodySize`) and fail with an `IOException` on
   * unknown or unsupported `Content-Encoding` values.
   *
   * `maxDecompressedSize` must be positive; invalid values fail fast with
   * [[IllegalArgumentException]] at construction time.
   */
  final case class Strict(maxDecompressedSize: Long = DefaultMaxDecompressedSize) extends ResponseDecompression {
    if (maxDecompressedSize <= 0L)
      throw new IllegalArgumentException(
        s"ResponseDecompression.Strict.maxDecompressedSize must be positive, got $maxDecompressedSize",
      )
  }

  /**
   * Decode known `gzip`/`x-gzip`/`deflate` response bodies up to
   * `maxDecompressedSize` decompressed bytes (further bounded by
   * `ClientConfig.maxResponseBodySize`), but pass responses with unknown or
   * unsupported `Content-Encoding` through unchanged instead of failing.
   *
   * `maxDecompressedSize` must be positive; invalid values fail fast with
   * [[IllegalArgumentException]] at construction time.
   */
  final case class NonStrict(maxDecompressedSize: Long = DefaultMaxDecompressedSize) extends ResponseDecompression {
    if (maxDecompressedSize <= 0L)
      throw new IllegalArgumentException(
        s"ResponseDecompression.NonStrict.maxDecompressedSize must be positive, got $maxDecompressedSize",
      )
  }

  implicit val disabledSchema: Schema[Disabled.type] = Schema.derived[Disabled.type]
  implicit val strictSchema: Schema[Strict]          = Schema.derived[Strict]
  implicit val nonStrictSchema: Schema[NonStrict]    = Schema.derived[NonStrict]
  implicit val schema: Schema[ResponseDecompression] = Schema.derived[ResponseDecompression]
}
