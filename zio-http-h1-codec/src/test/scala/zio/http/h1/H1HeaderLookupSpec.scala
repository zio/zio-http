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

import zio.blocks.chunk.Chunk
import zio.test._

/**
 * Pins the allocation-free per-name header accessors
 * ([[H1Headers.firstHeaderValue]] / [[H1Headers.headerValueCount]]) that the
 * request path uses instead of `headerValues(name).head` and
 * `headerValues(name).length`: both variants must agree exactly with the
 * `List`-building accessor, including duplicate fields under different letter
 * cases and the `null`-means-absent sentinel.
 */
object H1HeaderLookupSpec extends ZIOSpecDefault {

  private def eager(pairs: (String, String)*): H1Headers =
    H1Headers(pairs.map { case (name, value) => H1Header(name, value) }.toList)

  private def decodedHeaders(wire: String): H1Headers =
    new H1Decoder().feed(Chunk.fromArray(wire.getBytes("ISO-8859-1"))) match {
      case Right(request :: _) => request.headers
      case other               => throw new AssertionError("expected one decoded request, got " + other)
    }

  /** The eager view of slice-backed headers: the oracle variant. */
  private def eagerView(headers: H1Headers): H1Headers = H1Headers(headers.headerBlock.fields)

  override def spec = {
    val wire    = "POST /x HTTP/1.1\r\nHost: example.com\r\nContent-Length: 0\r\n" +
      "x-custom: a\r\nX-Custom: b\r\nX-Custom: c\r\n\r\n"
    val decoded = decodedHeaders(wire)
    val names   = List("Host", "host", "Content-Length", "content-length", "X-Custom", "x-custom", "absent")

    suite("H1HeaderLookupSpec")(
      suite("firstHeaderValue")(
        test("returns the first value and null for an absent name") {
          val headers = eager("Host" -> "example.com", "X-Dup" -> "first", "X-Dup" -> "second")
          assertTrue(
            headers.firstHeaderValue("Host") == "example.com",
            headers.firstHeaderValue("host") == "example.com",
            headers.firstHeaderValue("X-Dup") == "first",
            headers.firstHeaderValue("X-Missing") == null,
          )
        },
        test("agrees with the slice-backed variant of a decoded request") {
          assertTrue(
            decoded.isSliceBacked,
            decoded.firstHeaderValue("Host") == "example.com",
            decoded.firstHeaderValue("X-Custom") == "a",
            decoded.firstHeaderValue("nope") == null,
          )
        },
      ),
      suite("headerValueCount")(
        test("counts every field case-insensitively") {
          val headers = eager("a" -> "1", "B" -> "2", "b" -> "3", "c" -> "4")
          assertTrue(
            headers.headerValueCount("b") == 2,
            headers.headerValueCount("A") == 1,
            headers.headerValueCount("missing") == 0,
          )
        },
        test("agrees with headerValues on both variants for every name") {
          val variants = List(eagerView(decoded), decoded)
          assertTrue(
            variants.forall(h => names.forall(n => h.headerValueCount(n) == h.headerValues(n).length)),
            variants.forall { h =>
              names.forall { n =>
                val expected = h.headerValues(n).headOption.orNull
                h.firstHeaderValue(n) == expected
              }
            },
          )
        },
      ),
      suite("framing resolution after the lookup change")(
        test("a duplicate Content-Length still resolves to an ambiguous-framing error") {
          val headers = eager("Host" -> "x", "Content-Length" -> "3", "Content-Length" -> "3")
          assertTrue(H1Framing.resolve(headers, H1Limits.Default, isResponse = false, 0, "POST").isLeft)
        },
        test("Transfer-Encoding plus Content-Length is still rejected") {
          val headers = eager("Host" -> "x", "Content-Length" -> "3", "Transfer-Encoding" -> "chunked")
          assertTrue(H1Framing.resolve(headers, H1Limits.Default, isResponse = false, 0, "POST").isLeft)
        },
        test("an unsupported transfer coding keeps the raw value in the message") {
          val headers = eager("Host" -> "x", "Transfer-Encoding" -> " gzip ")
          H1Framing.resolve(headers, H1Limits.Default, isResponse = false, 0, "POST") match {
            case Left(error)  => assertTrue(error.message.contains("' gzip '"))
            case Right(value) => assertTrue(s"expected a rejection, got $value" == "")
          }
        },
      ),
    )
  }
}
