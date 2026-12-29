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

/**
 * Client-local glue over the shared compression engine: injects
 * `Accept-Encoding` from [[ClientConfig.responseDecompression]] and decodes
 * buffered or streaming response bodies.
 */
private[http] object ClientDecompression {

  def withAcceptEncoding(request: Request, config: ClientConfig): Request =
    if (!config.responseDecompression.enabled || request.headers.has("accept-encoding")) request
    else
      Compression.acceptEncodingValue(config.responseDecompression) match {
        case Some(value) => request.addHeader("accept-encoding", value)
        case None        => request
      }

  def decodeFinal(request: Request, response: Response, config: ClientConfig): Response =
    decode(request, response, config, buffered = false)

  def decodeBuffered(request: Request, response: Response, config: ClientConfig): Response =
    decode(request, response, config, buffered = true)

  private def decode(request: Request, response: Response, config: ClientConfig, buffered: Boolean): Response =
    if (request.method == Method.HEAD || !config.responseDecompression.enabled) response
    else
      Compression.clientDecodePlan(response, config.responseDecompression, config.maxResponseBodySize) match {
        case Left(unchanged)       => unchanged
        case Right((codings, cap)) =>
          Compression.decodeClientBody(
            response,
            codings,
            config.responseDecompression,
            cap,
            buffered,
            limit => ResponseBodyTooLarge(limit),
            detail => new IOException("Malformed compressed response body: " + detail),
          )
      }
}
