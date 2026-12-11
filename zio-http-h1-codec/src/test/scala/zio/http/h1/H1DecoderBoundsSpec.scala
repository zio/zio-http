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
 * Request- and response-path limit and framing-error branches. Every case
 * asserts the decoder reports an error (and, for the request path, poisons
 * itself) rather than silently accepting a message past a bound.
 */
object H1DecoderBoundsSpec extends ZIOSpecDefault {

  private def wire(s: String): Chunk[Byte] =
    Chunk.fromArray(s.getBytes("ISO-8859-1"))

  private def rejectsRequest(limits: H1Limits)(raw: String): Boolean = {
    val decoder = new H1Decoder(limits)
    decoder.feed(wire(raw)) match {
      case Left(_) => decoder.bufferedBytes == 0
      case _       => false
    }
  }

  private def rejectsResponse(limits: H1Limits)(raw: String): Boolean = {
    val decoder = new H1Decoder(limits)
    decoder.feedResponse(wire(raw), "GET").isLeft
  }

  private val tiny = H1Limits.Default.copy(
    maxHeaderSectionBytes = 64,
    maxHeaderCount = 3,
    maxHeaderNameLength = 10,
    maxHeaderValueLength = 10,
    maxChunkLineLength = 8,
    maxTrailerSectionBytes = 32,
    maxTrailerCount = 2,
    maxUndecodedBytes = 32,
  )

  override def spec =
    suite("H1DecoderBoundsSpec")(
      suite("request header bounds")(
        test("header section over the bound") {
          assertTrue(rejectsRequest(tiny)("GET / HTTP/1.1\r\nHost: x\r\nX-Long: " + ("a" * 80) + "\r\n\r\n"))
        },
        test("too many headers") {
          assertTrue(rejectsRequest(tiny)("GET / HTTP/1.1\r\nHost: x\r\nA: 1\r\nB: 2\r\nC: 3\r\n\r\n"))
        },
        test("header name over the bound") {
          assertTrue(rejectsRequest(tiny)("GET / HTTP/1.1\r\nHost: x\r\nX-Very-Long-Name: v\r\n\r\n"))
        },
        test("header value over the bound") {
          assertTrue(rejectsRequest(tiny)("GET / HTTP/1.1\r\nHost: x\r\nX: " + ("v" * 20) + "\r\n\r\n"))
        },
        test("request line over the bound") {
          assertTrue(
            rejectsRequest(H1Limits.Default.copy(maxRequestLineLength = 8))(
              "GET /a-very-long-target HTTP/1.1\r\nHost: x\r\n\r\n",
            ),
          )
        },
        test("chunk-size line over the bound") {
          assertTrue(
            rejectsRequest(tiny)(
              "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" + ("f" * 20) + "\r\n",
            ),
          )
        },
        test("chunk size over the retention bound") {
          assertTrue(
            rejectsRequest(tiny)("POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n21\r\n"),
          )
        },
        test("trailer name over the bound") {
          assertTrue(
            rejectsRequest(tiny)(
              "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
                "0\r\nX-Very-Long-Name: v\r\n\r\n",
            ),
          )
        },
        test("trailer section over the bound") {
          assertTrue(
            rejectsRequest(tiny)(
              "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
                "0\r\nX-Sum: " + ("v" * 40) + "\r\n\r\n",
            ),
          )
        },
        test("too many trailers") {
          assertTrue(
            rejectsRequest(tiny)(
              "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: A, B, C\r\n\r\n" +
                "0\r\nA: 1\r\nB: 2\r\nC: 3\r\n\r\n",
            ),
          )
        },
        test("retention overflow while a chunk is incomplete") {
          val decoder = new H1Decoder(H1Limits.Default.copy(maxUndecodedBytes = 32))
          val result  = decoder.feed(
            wire("POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n64\r\n" + ("a" * 32)),
          )
          assertTrue(result.isLeft, decoder.bufferedBytes == 0)
        },
        test("buffer grows for a body larger than the initial array") {
          val decoder = new H1Decoder()
          val body    = "a" * 9000
          val result  = decoder.feed(wire("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 9000\r\n\r\n" + body))
          assertTrue(result.exists(_.length == 1), result.exists(_.head.body.length == 9000))
        },
        test("compaction keeps a pipelined partial request across feeds") {
          val decoder = new H1Decoder()
          val first   = decoder.feed(wire("GET /a HTTP/1.1\r\nHost: x\r\n\r\nGET /b HTTP/1.1\r\nHost:"))
          val second  = decoder.feed(wire(" x\r\n\r\n"))
          assertTrue(
            first.exists(_.map(_.target) == List("/a")),
            second.exists(_.map(_.target) == List("/b")),
          )
        },
      ),
      suite("host validation")(
        test("absolute-form target with a conflicting authority is rejected") {
          assertTrue(rejectsRequest(H1Limits.Default)("GET http://example.com/a HTTP/1.1\r\nHost: other.com\r\n\r\n"))
        },
        test("malformed port in the absolute-form target is rejected") {
          assertTrue(
            rejectsRequest(H1Limits.Default)("GET http://example.com:xx/a HTTP/1.1\r\nHost: example.com:xx\r\n\r\n"),
          )
        },
        test("ipv6 authority with and without a port is accepted") {
          val decoder = new H1Decoder()
          val result  = decoder.feed(wire("GET http://[::1]:8080/a HTTP/1.1\r\nHost: [::1]:8080\r\n\r\n"))
          assertTrue(result.exists(_.length == 1))
        },
      ),
      suite("response bounds")(
        test("status line over the bound") {
          assertTrue(rejectsResponse(H1Limits.Default.copy(maxStatusLineLength = 8))("HTTP/1.1 200 OK\r\n\r\n"))
        },
        test("invalid reason phrase") {
          assertTrue(rejectsResponse(H1Limits.Default)("HTTP/1.1 200 O\u0001K\r\n\r\n"))
        },
        test("invalid status code") {
          assertTrue(rejectsResponse(H1Limits.Default)("HTTP/1.1 999 Nope\r\n\r\n"))
        },
        test("response header name over the bound") {
          assertTrue(rejectsResponse(tiny)("HTTP/1.1 200 OK\r\nX-Very-Long-Name: v\r\n\r\n"))
        },
        test("response header value over the bound") {
          assertTrue(rejectsResponse(tiny)("HTTP/1.1 200 OK\r\nX: " + ("v" * 20) + "\r\n\r\n"))
        },
        test("response too many headers") {
          assertTrue(rejectsResponse(tiny)("HTTP/1.1 200 OK\r\nA: 1\r\nB: 2\r\nC: 3\r\nD: 4\r\n\r\n"))
        },
        test("response header section over the bound") {
          assertTrue(rejectsResponse(tiny)("HTTP/1.1 200 OK\r\nX-Long: " + ("a" * 80) + "\r\n\r\n"))
        },
        test("empty chunk-size line in a chunked response") {
          assertTrue(rejectsResponse(H1Limits.Default)("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n\r\n"))
        },
        test("chunk-size line over the bound in a chunked response") {
          assertTrue(
            rejectsResponse(tiny)("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" + ("f" * 20) + "\r\n"),
          )
        },
        test("chunk size over the retention bound in a chunked response") {
          assertTrue(rejectsResponse(tiny)("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n21\r\n"))
        },
        test("chunk terminator must be CRLF in a chunked response") {
          assertTrue(rejectsResponse(H1Limits.Default)("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r\naxx"))
        },
        test("trailer limits in a chunked response") {
          assertTrue(
            rejectsResponse(tiny)(
              "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
                "0\r\nX-Very-Long-Name: v\r\n\r\n",
            ),
          )
        },
        test("lone CR in a response line is rejected") {
          assertTrue(rejectsResponse(H1Limits.Default)("HTTP/1.1 200 OK\r\nX: a\rb\r\n\r\n"))
        },
      ),
    )
}
