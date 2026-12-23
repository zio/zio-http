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

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.http.schema.{BodyCodec, BodyDecodeError}
import zio.test.Assertion.{equalTo, hasField, isSome}
import zio.test.{Assertion, TestResult, assert}

/**
 * Ready-made `zio-test` [[Assertion]] values for [[Response]] checks.
 *
 * The matching extension methods on [[Response]] (`assertOk`, `assertStatus`,
 * `assertBody`, `assertHeader`) return a `TestResult` directly, while these
 * factories compose with `assert(response)(...)` and other `zio-test`
 * combinators.
 */
object TestAssertions {

  /** Asserts that the response status equals `expected`. */
  def assertStatus(expected: Status): Assertion[Response] =
    hasField("status", (response: Response) => response.status, equalTo(expected))

  /** Asserts that the response status is `200 OK`. */
  def assertOk: Assertion[Response] =
    assertStatus(Status.Ok)

  /** Asserts that the response carries `name` with the exact value `value`. */
  def assertHeader(name: String, value: String): Assertion[Response] =
    hasField(
      s"header[$name]",
      (response: Response) => response.headers.rawGet(name).toOption,
      isSome(equalTo(value)),
    )

  /**
   * Asserts that the response body decodes to `expected` with `BodyCodec[A]`.
   */
  def assertBody[A](expected: A)(implicit codec: BodyCodec[A]): Assertion[Response] = {
    val expectedResult: A | BodyDecodeError = expected
    hasField(
      "body",
      (response: Response) => codec.decode(response.body, Maybe.present(response.body.contentType)),
      equalTo(expectedResult),
    )
  }

  /** Asserts that the response body is exactly the UTF-8 text `expected`. */
  def assertBodyText(expected: String): Assertion[Response] =
    hasField("body text", (response: Response) => response.body.asString(), equalTo(expected))

  /** Decodes `response.body` as `A` with `BodyCodec[A]`. */
  def bodyAs[A](response: Response)(implicit codec: BodyCodec[A]): A | BodyDecodeError =
    codec.decode(response.body, Maybe.present(response.body.contentType))
}

/**
 * Request builders and response assertions for the synchronous 4.x testkit.
 *
 * All members are implicit enrichments in package `zio.http`, so
 * `import zio.http.*` is enough to use them alongside [[TestServer]],
 * [[TestClient]] and [[LiveTestServer]].
 */
implicit final class RequestBuilderOps(private val companion: Request.type) {

  /** Creates a `POST` request carrying `value` encoded with [[BodyCodec]]. */
  def postJson[A](url: URL, value: A)(implicit codec: BodyCodec[A]): Request =
    Request.post(url, Body.empty).body(codec.encode(value))

  /** Creates a `PUT` request carrying `value` encoded with [[BodyCodec]]. */
  def putJson[A](url: URL, value: A)(implicit codec: BodyCodec[A]): Request =
    Request.put(url, Body.empty).body(codec.encode(value))

  /** Creates a `PATCH` request carrying `value` encoded with [[BodyCodec]]. */
  def patchJson[A](url: URL, value: A)(implicit codec: BodyCodec[A]): Request =
    Request.patch(url, Body.empty).body(codec.encode(value))

  /** Creates a `DELETE` request carrying `value` encoded with [[BodyCodec]]. */
  def deleteJson[A](url: URL, value: A)(implicit codec: BodyCodec[A]): Request =
    Request.delete(url).body(codec.encode(value))

  /** Creates a `GET` request carrying `value` encoded with [[BodyCodec]]. */
  def getJson[A](url: URL, value: A)(implicit codec: BodyCodec[A]): Request =
    Request.get(url).body(codec.encode(value))

  /**
   * Creates a `POST` multipart request from `form` with a generated boundary.
   */
  def multipart(url: URL, form: MultipartForm): Request =
    multipart(url, form, Boundary.generate)

  /** Creates a `POST` multipart request from `form` with `boundary`. */
  def multipart(url: URL, form: MultipartForm, boundary: Boundary): Request =
    multipart(Method.POST, url, form, boundary)

  /**
   * Creates a multipart request with `method` from `form` and a generated
   * boundary.
   */
  def multipart(method: Method, url: URL, form: MultipartForm): Request =
    multipart(method, url, form, Boundary.generate)

  /** Creates a multipart request with `method` from `form` and `boundary`. */
  def multipart(method: Method, url: URL, form: MultipartForm, boundary: Boundary): Request =
    Request(method, url, Headers.empty, Body.empty, Version.`HTTP/1.1`)
      .body(MultipartForm.encode(form, boundary))

  /**
   * Creates a `POST` multipart request from individual parts with a generated
   * boundary.
   */
  def multipart(url: URL, parts: MultipartPart*): Request =
    multipart(url, MultipartForm(Chunk.fromIterable(parts)))

  /** Alias for `Request.multipart(url, form)`. */
  def postMultipart(url: URL, form: MultipartForm): Request =
    multipart(url, form)

  /** Alias for `Request.multipart(url, form, boundary)`. */
  def postMultipart(url: URL, form: MultipartForm, boundary: Boundary): Request =
    multipart(url, form, boundary)
}

/** Synchronous response accessors and `TestResult` assertions. */
implicit final class ResponseTestOps(private val response: Response) {

  /** Decodes this response body as `A` with [[BodyCodec]]. */
  def bodyAs[A](implicit codec: BodyCodec[A]): A | BodyDecodeError =
    TestAssertions.bodyAs(response)

  /** Asserts that this response is `200 OK`. */
  def assertOk: TestResult =
    assert(response)(TestAssertions.assertOk)

  /** Asserts that this response has `status`. */
  def assertStatus(status: Status): TestResult =
    assert(response)(TestAssertions.assertStatus(status))

  /** Asserts that this response carries `name` with the exact value `value`. */
  def assertHeader(name: String, value: String): TestResult =
    assert(response)(TestAssertions.assertHeader(name, value))

  /**
   * Asserts that this response body decodes to `expected` with [[BodyCodec]].
   */
  def assertBody[A](expected: A)(implicit codec: BodyCodec[A]): TestResult =
    assert(response)(TestAssertions.assertBody(expected))

  /** Asserts that this response body is exactly the UTF-8 text `expected`. */
  def assertBodyText(expected: String): TestResult =
    assert(response)(TestAssertions.assertBodyText(expected))
}
