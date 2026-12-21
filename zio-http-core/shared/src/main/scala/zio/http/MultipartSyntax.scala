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

import zio.blocks.streams.Stream

/**
 * Multipart extension methods brought into scope by `import zio.http.*`.
 */
extension(request: Request) {

  /**
   * Decodes this request's body as `multipart/form-data`, taking the boundary
   * from `request.contentType.boundary` only. Returns
   * [[MultipartError.MissingBoundary]] when that boundary is absent.
   */
  def asMultipartForm: Either[MultipartError, MultipartForm] =
    MultipartForm.decode(request, MultipartLimits.Default)

  /** Decodes this request's body as `multipart/form-data` under `limits`. */
  def asMultipartForm(limits: MultipartLimits): Either[MultipartError, MultipartForm] =
    MultipartForm.decode(request, limits)
}

extension(body: Body) {

  /**
   * Decodes this body as `multipart/form-data`, taking the boundary from
   * `body.contentType.boundary` only.
   */
  def asMultipartForm: Either[MultipartError, MultipartForm] =
    MultipartForm.decode(body, MultipartLimits.Default)

  /** Decodes this body as `multipart/form-data` under `limits`. */
  def asMultipartForm(limits: MultipartLimits): Either[MultipartError, MultipartForm] =
    MultipartForm.decode(body, limits)

  /**
   * Streams parts of this body incrementally, taking the boundary from
   * `body.contentType.boundary` only.
   */
  def asMultipartFormStream: Stream[MultipartError, MultipartPart] =
    MultipartForm.decodeStream(body, MultipartLimits.Default)

  /** Streams parts of this body incrementally under `limits`. */
  def asMultipartFormStream(limits: MultipartLimits): Stream[MultipartError, MultipartPart] =
    MultipartForm.decodeStream(body, limits)
}

extension(companion: Body.type) {

  /** Encodes `form` with the supplied boundary as a multipart body. */
  def fromMultipartForm(form: MultipartForm, boundary: Boundary): Body =
    MultipartForm.encode(form, boundary)

  /** Encodes `form` with a generated boundary as a multipart body. */
  def fromMultipartForm(form: MultipartForm): Body =
    MultipartForm.encode(form)
}
