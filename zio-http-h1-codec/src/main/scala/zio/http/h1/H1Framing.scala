/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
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

package zio.http.h1

object H1Framing {
  def resolve(
    headers: H1Headers,
    limits: H1Limits,
    isResponse: Boolean,
    statusCode: Int,
    requestMethod: String,
  ): Either[H1Error, H1BodyFraming] = {
    val contentLengthCount    = headers.headerValueCount("Content-Length")
    val transferEncodingCount = headers.headerValueCount("Transfer-Encoding")
    val trailerAnnounced      = headers.contains("Trailer")

    if (isNoBodyResponse(isResponse, statusCode, requestMethod)) {
      if (transferEncodingCount > 0)
        Left(H1Error.AmbiguousFraming("Transfer-Encoding is forbidden on a bodyless response"))
      else Right(H1BodyFraming.Empty)
    } else if (transferEncodingCount > 0 && contentLengthCount > 0) {
      Left(H1Error.AmbiguousFraming("Transfer-Encoding and Content-Length must not be combined"))
    } else if (contentLengthCount > 1) {
      Left(H1Error.AmbiguousFraming("duplicate Content-Length"))
    } else if (transferEncodingCount > 1) {
      Left(H1Error.AmbiguousFraming("duplicate Transfer-Encoding"))
    } else if (trailerAnnounced && transferEncodingCount == 0) {
      Left(H1Error.AmbiguousFraming("Trailer requires chunked framing"))
    } else if (transferEncodingCount == 1) {
      val raw    = headers.firstHeaderValue("Transfer-Encoding")
      val coding = H1Validation.trimOWS(if (raw == null) "" else raw)
      if (!H1Validation.equalsIgnoreCase(coding, "chunked"))
        Left(H1Error.AmbiguousFraming("unsupported transfer coding: '" + raw + "'"))
      else Right(H1BodyFraming.Chunked)
    } else if (contentLengthCount == 1) {
      val raw    = headers.firstHeaderValue("Content-Length")
      val length = H1Validation.parseContentLength(H1Validation.trimOWS(if (raw == null) "" else raw))
      if (length < 0L) Left(H1Error.InvalidMessage("invalid Content-Length: '" + raw + "'"))
      else if (length > limits.maxUndecodedBytes.toLong)
        Left(H1Error.BodyTooLarge("Content-Length " + length + " exceeds the retention bound"))
      else Right(H1BodyFraming.Fixed(length))
    } else {
      Right(H1BodyFraming.Empty)
    }
  }

  private def isNoBodyResponse(isResponse: Boolean, statusCode: Int, requestMethod: String): Boolean =
    isResponse && ((statusCode >= 100 && statusCode <= 199) || statusCode == 204 || statusCode == 304 ||
      H1Validation.equalsIgnoreCase(requestMethod, "HEAD"))
}
