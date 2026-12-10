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
 * Deterministic linearity and split-equivalence proofs for the resumable
 * response decoder. A response head or chunked body arriving one byte per feed
 * must decode correctly while the scanner examines each buffered byte O(1)
 * times, witnessed by [[H1Decoder.scannedBytes]] staying within a small
 * constant multiple of the message size; two-part feeds must be byte-identical
 * to a single feed at every split point. Also pins the response-path mid-scan
 * line caps, which now fire before a CRLF arrives exactly like the request
 * path.
 */
object H1ResponseDecoderLinearitySpec extends ZIOSpecDefault {
  override def spec =
    suite("H1ResponseDecoderLinearitySpec")(
      suite("drip-fed response decoding is linear")(
        test("decodes a 32 KB status+headers response delivered one byte per feed with linear scan work") {
          val message  = bigResponseHead
          val decoder  = new H1Decoder()
          var decoded  = List.empty[H1Response]
          var failed   = Option.empty[H1Error]
          var index    = 0
          var lastSeen = 0L
          var monotone = true
          while (index < message.length && failed.isEmpty) {
            decoder.feedResponse(message.slice(index, index + 1), "GET") match {
              case Right(msgs) => decoded = decoded ++ msgs
              case Left(error) => failed = Some(error)
            }
            if (decoder.scannedBytes < lastSeen) monotone = false
            lastSeen = decoder.scannedBytes
            index += 1
          }

          assertTrue(
            message.length >= 32000 &&
              failed.isEmpty &&
              decoded.length == 1 &&
              decoded.head.status == 200 &&
              decoded.head.reason == "OK" &&
              decoded.head.headers.fields.length == 4 &&
              decoded.head.body == Chunk.empty &&
              decoded.head.framing == H1BodyFraming.Empty &&
              decoder.bufferedBytes == 0 &&
              monotone &&
              decoder.scannedBytes <= 8L * message.length.toLong,
          )
        },
        test("decodes a 256 KB chunked response body delivered one byte per feed with linear scan work") {
          val message  = bigChunkedResponse
          val decoder  = new H1Decoder()
          var decoded  = List.empty[H1Response]
          var failed   = Option.empty[H1Error]
          var index    = 0
          var lastSeen = 0L
          var monotone = true
          while (index < message.length && failed.isEmpty) {
            decoder.feedResponse(message.slice(index, index + 1), "GET") match {
              case Right(msgs) => decoded = decoded ++ msgs
              case Left(error) => failed = Some(error)
            }
            if (decoder.scannedBytes < lastSeen) monotone = false
            lastSeen = decoder.scannedBytes
            index += 1
          }

          assertTrue(
            decoded.length == 1 &&
              failed.isEmpty &&
              decoded.head.body.length == 256 * 1024 &&
              decoded.head.framing == H1BodyFraming.Chunked &&
              decoded.head.body == wire("b" * (256 * 1024)) &&
              decoder.bufferedBytes == 0 &&
              monotone &&
              decoder.scannedBytes <= 8L * message.length.toLong,
          )
        },
      ),
      suite("every response split point decodes identically")(
        test("a two-part feed is byte-identical to a single feed") {
          val corpus = responseCorpus
          val checks = corpus.forall { case (raw, method) =>
            val bytes  = wire(raw)
            val single = {
              val decoder = new H1Decoder()
              val result  = decoder.feedResponse(bytes, method)
              (decoder.bufferedBytes == 0 && result.isRight && result.exists(_.nonEmpty), result)
            }
            single._1 && (0 to bytes.length).forall { split =>
              val decoder = new H1Decoder()
              val result  = for {
                a <- decoder.feedResponse(bytes.take(split), method)
                b <- decoder.feedResponse(bytes.drop(split), method)
              } yield a ++ b
              decoder.bufferedBytes == 0 && result == single._2
            }
          }

          assertTrue(checks)
        },
        test("scan work across split points is monotone and stays linear") {
          val corpus = responseCorpus
          val checks = corpus.forall { case (raw, method) =>
            val bytes = wire(raw)
            (0 to bytes.length).forall { split =>
              val decoder  = new H1Decoder()
              var lastSeen = 0L
              var monotone = true
              val first    = decoder.feedResponse(bytes.take(split), method)
              monotone = monotone && decoder.scannedBytes >= lastSeen
              lastSeen = decoder.scannedBytes
              val second   = decoder.feedResponse(bytes.drop(split), method)
              monotone = monotone && decoder.scannedBytes >= lastSeen && second.isRight
              lastSeen = decoder.scannedBytes
              first.isRight &&
              monotone &&
              decoder.bufferedBytes == 0 &&
              lastSeen <= 8L * bytes.length.toLong
            }
          }

          assertTrue(checks)
        },
      ),
      suite("response line caps fire during the scan, before the terminator")(
        test("rejects an unterminated status line as soon as it exceeds the cap") {
          val decoder = new H1Decoder(H1Limits.Default.copy(maxStatusLineLength = 16))
          val bytes   = wire("X" * 17)
          var failure = Option.empty[H1Error]
          var index   = 0
          while (index < bytes.length && failure.isEmpty) {
            decoder.feedResponse(bytes.slice(index, index + 1), "GET") match {
              case Right(_)  => ()
              case Left(err) => failure = Some(err)
            }
            index += 1
          }

          assertTrue(
            failure.exists(_.isInstanceOf[H1Error.LineTooLong]) &&
              index == 17 &&
              decoder.poisoned,
          )
        },
        test("rejects an unterminated response header line that would exceed the section bound") {
          val decoder = new H1Decoder(H1Limits.Default.copy(maxHeaderSectionBytes = 64))
          val head    = wire("HTTP/1.1 200 OK\r\nX-A: ")

          val first  = decoder.feedResponse(head, "GET")
          val second = decoder.feedResponse(wire("a" * 80), "GET")

          assertTrue(
            first == Right(Nil) &&
              is[H1Error.HeaderSectionTooLarge](second) &&
              decoder.poisoned,
          )
        },
        test("rejects an unterminated chunk-size line in a response as soon as it exceeds the cap") {
          val decoder = new H1Decoder(H1Limits.Default.copy(maxChunkLineLength = 4))
          val head    = wire("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")

          val first  = decoder.feedResponse(head, "GET")
          val second = decoder.feedResponse(wire("FFFFF"), "GET")

          assertTrue(
            first == Right(Nil) &&
              is[H1Error.LineTooLong](second) &&
              decoder.poisoned,
          )
        },
        test("rejects an unterminated response trailer line that would exceed the trailer section bound") {
          val decoder = new H1Decoder(H1Limits.Default.copy(maxTrailerSectionBytes = 16))
          val head    = wire("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n")

          val first  = decoder.feedResponse(head, "GET")
          val second = decoder.feedResponse(wire("X-T: " + "a" * 30), "GET")

          assertTrue(
            first == Right(Nil) &&
              is[H1Error.TrailerSectionTooLarge](second) &&
              decoder.poisoned,
          )
        },
      ),
    )

  /**
   * A fixed-length 200 response whose status line plus header section is ~32
   * KB: the status line, four `X-Pad` fields with near-maximum values, and the
   * blank terminator. Header-section bytes total 32719 <= 32768 and every value
   * stays under `maxHeaderValueLength` (8192), so the head is legal under the
   * default limits.
   */
  private def bigResponseHead: Chunk[Byte] = {
    val sb     = new StringBuilder
    sb.append("HTTP/1.1 200 OK\r\n")
    val values = List(8170, 8170, 8170, 8169)
    var i      = 0
    while (i < values.length) {
      sb.append("X-Pad").append(i).append(": ")
      var j = 0
      while (j < values(i)) {
        sb.append('a')
        j += 1
      }
      sb.append("\r\n")
      i += 1
    }
    sb.append("\r\n")
    wire(sb.toString)
  }

  /**
   * A chunked 200 response whose body is exactly 256 KB: 64 chunks of 4096 `b`
   * bytes, no trailers. The whole message stays far below the default retention
   * bound, so a one-byte-per-feed delivery must decode without error.
   */
  private def bigChunkedResponse: Chunk[Byte] = {
    val sb    = new StringBuilder
    sb.append("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
    var chunk = 0
    while (chunk < 64) {
      sb.append("1000\r\n")
      var j = 0
      while (j < 4096) {
        sb.append('b')
        j += 1
      }
      sb.append("\r\n")
      chunk += 1
    }
    sb.append("0\r\n\r\n")
    wire(sb.toString)
  }

  /** Fixed 200, no-content 204, chunked with trailers, and a HEAD response. */
  private def responseCorpus: List[(String, String)] =
    List(
      "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello"                                               -> "GET",
      "HTTP/1.1 204 No Content\r\nContent-Length: 5\r\n\r\n"                                            -> "GET",
      "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
        "5\r\nhello\r\n6\r\n world\r\n0\r\nX-Sum: 9\r\n\r\n"                                            -> "GET",
      "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n"                                                    -> "HEAD",
      "HTTP/1.1 103 Early Hints\r\nLink: </s>\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello" -> "GET",
    )

  private def wire(s: String): Chunk[Byte] =
    Chunk.fromArray(s.getBytes("ISO-8859-1"))

  private def is[E <: H1Error](result: Either[H1Error, Any])(implicit tag: scala.reflect.ClassTag[E]): Boolean =
    result match {
      case Left(error) if tag.runtimeClass.isInstance(error) => true
      case _                                                 => false
    }
}
