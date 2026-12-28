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

import java.util.Locale

import zio.blocks.chunk.Chunk
import zio.blocks.schema.Schema

/** A content coding supported by the compression subsystem. */
sealed trait Coding extends Product with Serializable {
  def token: String
}

object Coding {
  case object Gzip    extends Coding { val token: String = "gzip"    }
  case object Deflate extends Coding { val token: String = "deflate" }
  case object Brotli  extends Coding { val token: String = "br"      }
  case object Zstd    extends Coding { val token: String = "zstd"    }

  val all: Chunk[Coding] = Chunk(Gzip, Deflate, Brotli, Zstd)

  /**
   * Server preference order when q-values tie, and client advertisement order.
   */
  val defaultOrder: Chunk[Coding] = Chunk(Zstd, Brotli, Gzip, Deflate)

  def fromToken(token: String): Option[Coding] =
    token.toLowerCase(Locale.ROOT) match {
      case "gzip" | "x-gzip" => Some(Gzip)
      case "deflate"         => Some(Deflate)
      case "br"              => Some(Brotli)
      case "zstd"            => Some(Zstd)
      case _                 => None
    }

  implicit val schema: Schema[Coding] = Schema.derived[Coding]
}

/** Brotli encoder mode. */
sealed trait BrotliMode extends Product with Serializable {
  def value: Int
}

object BrotliMode {
  case object Generic extends BrotliMode { val value: Int = 0 }
  case object Text    extends BrotliMode { val value: Int = 1 }
  case object Font    extends BrotliMode { val value: Int = 2 }

  implicit val schema: Schema[BrotliMode] = Schema.derived[BrotliMode]
}

/** Per-coding encoder settings. Instances validate their own ranges. */
sealed trait CompressionAlgorithm extends Product with Serializable {
  def coding: Coding
}

object CompressionAlgorithm {
  final case class Gzip(level: Int = 6) extends CompressionAlgorithm {
    if (level < 0 || level > 9)
      throw new IllegalArgumentException(s"Gzip level must be in [0, 9], got $level")
    def coding: Coding = Coding.Gzip
  }

  final case class Deflate(level: Int = 6) extends CompressionAlgorithm {
    if (level < 0 || level > 9)
      throw new IllegalArgumentException(s"Deflate level must be in [0, 9], got $level")
    def coding: Coding = Coding.Deflate
  }

  final case class Brotli(
    quality: Int = 4,
    window: Int = 22,
    mode: BrotliMode = BrotliMode.Generic,
  ) extends CompressionAlgorithm {
    if (quality < 0 || quality > 11)
      throw new IllegalArgumentException(s"Brotli quality must be in [0, 11], got $quality")
    if (window < 10 || window > 24)
      throw new IllegalArgumentException(s"Brotli window must be in [10, 24], got $window")
    def coding: Coding = Coding.Brotli
  }

  final case class Zstd(level: Int = 3) extends CompressionAlgorithm {
    if (level < 1 || level > 22)
      throw new IllegalArgumentException(s"Zstd level must be in [1, 22], got $level")
    def coding: Coding = Coding.Zstd
  }

  val defaultOrder: Chunk[CompressionAlgorithm] = Chunk(Zstd(), Brotli(), Gzip(), Deflate())

  implicit val schema: Schema[CompressionAlgorithm] = Schema.derived[CompressionAlgorithm]
}

/**
 * Server response-compression configuration.
 *
 * `algorithms` is both the set of enabled encoders and the server preference
 * order used when `Accept-Encoding` q-values tie. Codings unavailable on the
 * active backend are skipped during negotiation. `level` values and qualities
 * are validated on each [[CompressionAlgorithm]].
 */
final case class ResponseCompressionConfig(
  enabled: Boolean = true,
  algorithms: Chunk[CompressionAlgorithm] = CompressionAlgorithm.defaultOrder,
  minBodyBytes: Long = 1024L,
  mimeTypes: Option[Set[String]] = None,
) {
  if (minBodyBytes < 0L)
    throw new IllegalArgumentException(
      s"ResponseCompressionConfig.minBodyBytes must be non-negative, got $minBodyBytes",
    )
  if (algorithms.map(_.coding).distinct.length != algorithms.length)
    throw new IllegalArgumentException(
      s"ResponseCompressionConfig.algorithms must not contain duplicate codings, got ${algorithms.map(_.coding.token).mkString(",")}",
    )
}

object ResponseCompressionConfig {
  val default: ResponseCompressionConfig  = ResponseCompressionConfig()
  val disabled: ResponseCompressionConfig = ResponseCompressionConfig(enabled = false)

  implicit val schema: Schema[ResponseCompressionConfig] = Schema.derived[ResponseCompressionConfig]
}

/** Policy for a `Content-Encoding` token the decoder cannot handle. */
sealed trait UnknownCodingPolicy extends Product with Serializable

object UnknownCodingPolicy {
  case object Reject      extends UnknownCodingPolicy
  case object PassThrough extends UnknownCodingPolicy

  implicit val schema: Schema[UnknownCodingPolicy] = Schema.derived[UnknownCodingPolicy]
}

/**
 * Request- and response-body decompression configuration.
 *
 * `allowedCodings` lists the codings the decoder may process, in client
 * advertisement preference order. `maxDecompressedSize` bounds the output of
 * every stage in a coding chain as well as the final output. `maxChainLength`
 * bounds the number of stacked non-identity codings accepted.
 *
 * `zstdWindowLogMax` caps the ZStd decoder window (default 25, a 32 MiB
 * window), keeping a malicious frame from forcing an unbounded window
 * allocation; frames requiring a larger window are rejected.
 */
final case class DecompressionConfig(
  enabled: Boolean = true,
  allowedCodings: Chunk[Coding] = Coding.defaultOrder,
  unknownCoding: UnknownCodingPolicy = UnknownCodingPolicy.Reject,
  maxDecompressedSize: Long = DecompressionConfig.DefaultMaxDecompressedSize,
  maxChainLength: Int = 4,
  zstdWindowLogMax: Int = 25,
) {
  if (allowedCodings.distinct.length != allowedCodings.length)
    throw new IllegalArgumentException(
      s"DecompressionConfig.allowedCodings must not contain duplicates, got ${allowedCodings.map(_.token).mkString(",")}",
    )
  if (maxDecompressedSize <= 0L)
    throw new IllegalArgumentException(
      s"DecompressionConfig.maxDecompressedSize must be positive, got $maxDecompressedSize",
    )
  if (maxChainLength < 1)
    throw new IllegalArgumentException(
      s"DecompressionConfig.maxChainLength must be at least 1, got $maxChainLength",
    )
  if (zstdWindowLogMax < 10 || zstdWindowLogMax > 31)
    throw new IllegalArgumentException(
      s"DecompressionConfig.zstdWindowLogMax must be in [10, 31], got $zstdWindowLogMax",
    )
}

object DecompressionConfig {
  val DefaultMaxDecompressedSize: Long = 32L * 1024L * 1024L

  val default: DecompressionConfig = DecompressionConfig()

  /** Default server policy: decode known codings, reject unknown ones. */
  val serverDefault: DecompressionConfig = DecompressionConfig(unknownCoding = UnknownCodingPolicy.Reject)

  /**
   * Default client policy: advertise/decode available codings, pass unknown
   * through.
   */
  val clientDefault: DecompressionConfig = DecompressionConfig(unknownCoding = UnknownCodingPolicy.PassThrough)

  val disabled: DecompressionConfig = DecompressionConfig(enabled = false)

  implicit val schema: Schema[DecompressionConfig] = Schema.derived[DecompressionConfig]
}
