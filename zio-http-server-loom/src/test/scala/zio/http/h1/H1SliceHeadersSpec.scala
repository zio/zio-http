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

import java.nio.charset.StandardCharsets

import zio.blocks.chunk.Chunk
import zio.test._

/**
 * The decoder emits slice-backed headers; the transport wraps them with
 * `Headers.fromSlices`. This proves that view is identical to the eager
 * `String` + `HeadersBuilder` oracle for mixed-case names, duplicate names and
 * the normal `Headers` lookup surface.
 */
object H1SliceHeadersSpec extends ZIOSpecDefault {

  private val wire =
    "GET /slice HTTP/1.1\r\n" +
      "hOsT: example.com\r\n" +
      "X-Forwarded-For: 203.0.113.7\r\n" +
      "x-forwarded-for: 198.51.100.9\r\n" +
      "Content-Type: application/json; charset=UTF-8\r\n" +
      "Content-Length: 0\r\n" +
      "\r\n"

  private def decode(): Option[H1Request] =
    new H1Decoder().feed(Chunk.fromArray(wire.getBytes(StandardCharsets.ISO_8859_1))) match {
      case Right(request :: _) => Some(request)
      case _                   => None
    }

  override def spec =
    suite("H1SliceHeadersSpec")(
      test("the decoder emits slice-backed headers") {
        assertTrue(decode().exists(_.headers.isSliceBacked))
      },
      test("slice-backed Headers equal the eager HeadersBuilder oracle") {
        val request = decode()
        val slice   = request.map(r => H1Transport.buildHeaders(r.headers))
        val eager   = request.map(r => H1Transport.buildHeaders(H1Headers(r.headers.fields)))
        assertTrue(slice.isDefined, slice == eager)
      },
      test("mixed-case names are found and duplicate values keep wire order") {
        val headers = decode().map(r => H1Transport.buildHeaders(r.headers))
        assertTrue(
          headers.flatMap(_.rawGet("host").toOption) == Some("example.com"),
          headers.flatMap(_.rawGet("Content-Type").toOption) == Some("application/json; charset=UTF-8"),
          headers.map(_.rawGetAll("x-forwarded-for").toList) ==
            Some(List("203.0.113.7", "198.51.100.9")),
        )
      },
      test("constructed headers take the eager path") {
        val constructed = H1Headers(List(H1Header("Host", "example.com")))
        assertTrue(
          !constructed.isSliceBacked,
          H1Transport.buildHeaders(constructed) == H1Transport.buildHeaders(
            H1Headers(List(H1Header("host", "example.com"))),
          ),
        )
      },
    )
}
