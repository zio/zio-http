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
 * Typed failure returned while decoding a `multipart/form-data` body.
 */
sealed trait MultipartError extends Product with Serializable {

  /** Human-readable description of this failure. */
  def message: String
}

object MultipartError {

  /** The request or body `Content-Type` did not carry a multipart boundary. */
  case object MissingBoundary extends MultipartError {
    def message: String = "Missing multipart boundary"
  }

  /** The body violated the multipart framing or delimiter syntax. */
  final case class Malformed(detail: String) extends MultipartError {
    def message: String = "Malformed multipart body: " + detail
  }

  /**
   * The body ended before the headers, the closing boundary line, or the
   * expected part framing was complete.
   */
  final case class Incomplete(detail: String) extends MultipartError {
    def message: String = "Incomplete multipart body: " + detail
  }

  /**
   * A part header line or its `Content-Disposition`/`Content-Type` was invalid.
   */
  final case class InvalidPartHeader(detail: String) extends MultipartError {
    def message: String = "Invalid multipart part header: " + detail
  }

  /**
   * One of the configured [[MultipartLimits]] was exceeded.
   *
   * @param limit
   *   name of the exceeded limit (`parts`, `part-size`, `part-headers`,
   *   `preamble`)
   * @param actual
   *   observed value when the limit was crossed
   * @param maximum
   *   configured maximum
   */
  final case class ExceededLimits(limit: String, actual: Long, maximum: Long) extends MultipartError {
    def message: String = s"Multipart limit '$limit' exceeded: $actual > $maximum"
  }
}
