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

/**
 * Resource limits applied while decoding a `multipart/form-data` body.
 *
 * The defaults bound the number of parts, the size of one part's body, the
 * number of bytes allowed in a part's header block, and the size of the
 * preamble before the first boundary line. Decoders fail with
 * [[MultipartError.ExceededLimits]] instead of growing without bound when a
 * crafted upload crosses one of these limits.
 *
 * @param maxParts
 *   maximum number of parts accepted in one form (must be non-negative)
 * @param maxPartSizeBytes
 *   maximum number of body bytes accepted for a single part (must be
 *   non-negative)
 * @param maxPartHeaderBytes
 *   maximum number of header bytes accepted for a single part, including the
 *   terminating blank line (must be positive)
 * @param maxPreambleBytes
 *   maximum number of bytes accepted before the first boundary delimiter (must
 *   be non-negative)
 */
final case class MultipartLimits(
  maxParts: Int = MultipartLimits.DefaultMaxParts,
  maxPartSizeBytes: Long = MultipartLimits.DefaultMaxPartSizeBytes,
  maxPartHeaderBytes: Int = MultipartLimits.DefaultMaxPartHeaderBytes,
  maxPreambleBytes: Int = MultipartLimits.DefaultMaxPreambleBytes,
) {
  require(maxParts >= 0, s"maxParts must be non-negative, got $maxParts")
  require(maxPartSizeBytes >= 0L, s"maxPartSizeBytes must be non-negative, got $maxPartSizeBytes")
  require(maxPartHeaderBytes > 0, s"maxPartHeaderBytes must be positive, got $maxPartHeaderBytes")
  require(maxPreambleBytes >= 0, s"maxPreambleBytes must be non-negative, got $maxPreambleBytes")
}

object MultipartLimits {

  val DefaultMaxParts: Int           = 64
  val DefaultMaxPartSizeBytes: Long  = 8L * 1024L * 1024L
  val DefaultMaxPartHeaderBytes: Int = 16 * 1024
  val DefaultMaxPreambleBytes: Int   = 16 * 1024

  /**
   * The default limits: 64 parts, 8 MiB per part, 16 KiB of part headers, and
   * 16 KiB of preamble.
   */
  val Default: MultipartLimits = MultipartLimits()
}
