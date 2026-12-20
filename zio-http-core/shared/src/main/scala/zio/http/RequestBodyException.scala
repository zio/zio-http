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
 * Public, transport-neutral failure raised while a handler reads a live request
 * body.
 *
 * The engine has already applied the protocol consequence (HTTP/1.1 status and
 * close, or HTTP/2 stream reset); handlers should let it propagate instead of
 * turning it into a defect response. All request-body read failures from both
 * HTTP/1.1 and HTTP/2 surface as one of these cases, so handler code can match
 * on a single public type.
 *
 * Extends `RuntimeException` rather than `java.io.IOException`, so middleware
 * that catches `IOException` for file or stream failures (for example
 * `serveDirectory`) does not swallow a request-body failure and retry the
 * downstream handler.
 */
sealed abstract class RequestBodyException(message: String) extends RuntimeException(message)

object RequestBodyException {

  /** The body crossed the connector or route body limit. */
  final case class TooLarge(limit: Long)
      extends RequestBodyException("Request body exceeded the limit of " + limit + " bytes")

  /** The request-body framing or declared/actual length was invalid. */
  final case class Malformed(detail: String) extends RequestBodyException("Malformed request body: " + detail)

  /** The peer went away or the body deadline expired before completion. */
  final case class Aborted(detail: String) extends RequestBodyException("Request body aborted: " + detail)
}
