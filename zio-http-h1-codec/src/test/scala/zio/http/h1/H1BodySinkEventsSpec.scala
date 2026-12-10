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

import scala.collection.mutable.ListBuffer

import zio.blocks.chunk.Chunk
import zio.test._

/**
 * Pins the [[H1BodySink]] emission points: every event fires exactly once per
 * scanned unit, at the decoder's existing scan points, and the default
 * assembling sink keeps the decoder's historical output byte-identical
 * (requests, errors and the linearity counters).
 */
object H1BodySinkEventsSpec extends ZIOSpecDefault {

  /** Records the events and answers with the shipping default policy. */
  private final class RecordingSink(limits: H1Limits = H1Limits.Default) extends H1BodySink {
    private val delegate                = H1BodySink.assembling(limits)
    val events: ListBuffer[H1BodyEvent] = ListBuffer.empty

    def onEvent(event: H1BodyEvent): List[H1BodyDecision] = {
      events += event
      delegate.onEvent(event)
    }

    def recorded: List[H1BodyEvent] = events.toList
  }

  private def kinds(sink: RecordingSink): List[String] =
    sink.recorded.map {
      case H1BodyEvent.Head(method, headers)        => "Head(" + method + "," + headers.fields.length + ")"
      case H1BodyEvent.ChunkSize(size)              => "ChunkSize(" + size + ")"
      case H1BodyEvent.Data(bytes)                  => "Data(" + bytes + ")"
      case H1BodyEvent.ChunkEnd                     => "ChunkEnd"
      case H1BodyEvent.EndWithTrailers(trailers, n) => "EndWithTrailers(" + trailers.length + "," + n + ")"
      case H1BodyEvent.End                          => "End"
      case H1BodyEvent.Abort(error)                 => "Abort(" + error.getClass.getSimpleName + ")"
    }

  override def spec =
    suite("H1BodySinkEventsSpec")(
      suite("one event per scanned unit")(
        test("a bodyless request emits exactly one head event") {
          val sink    = new RecordingSink()
          val decoder = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(sink)

          val result = decoder.feed(wire("GET /a HTTP/1.1\r\nHost: x\r\n\r\n"))

          assertTrue(
            result.exists(_.length == 1),
            kinds(sink) == List("Head(GET,1)"),
            sink.recorded.forall(_.isInstanceOf[H1BodyEvent.Head]),
          )
        },
        test("a fixed body emits the head and one data event carrying its exact length") {
          val sink    = new RecordingSink()
          val decoder = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(sink)

          val result = decoder.feed(wire("POST /s HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello"))

          assertTrue(
            result.exists(_.head.body == wire("hello")),
            kinds(sink) == List("Head(POST,2)", "Data(5)"),
          )
        },
        test("each chunk emits size, data and chunk-end once, then the whole trailer section") {
          val sink    = new RecordingSink()
          val decoder = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(sink)

          val result = decoder.feed(
            wire(
              "POST /u HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
                "3\r\nabc\r\n2\r\nde\r\n0\r\nX-Sum: 5\r\n\r\n",
            ),
          )

          assertTrue(
            result.exists(_.head.body == wire("abcde")),
            result.exists(_.head.trailers == H1Headers(List(H1Header("X-Sum", "5")))),
            kinds(sink) == List(
              "Head(POST,3)",
              "ChunkSize(3)",
              "Data(3)",
              "ChunkEnd",
              "ChunkSize(2)",
              "Data(2)",
              "ChunkEnd",
              "ChunkSize(0)",
              "EndWithTrailers(1,10)",
            ),
          )
        },
        test("drip-fed delivery emits the same event sequence as one feed") {
          val bytes = wire(
            "POST /u HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
          )
          val one   = new RecordingSink()
          val drip  = new RecordingSink()
          val whole = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(one)
          val split = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(drip)

          whole.feed(bytes)
          var index = 0
          while (index < bytes.length) {
            split.feed(bytes.slice(index, index + 1))
            index += 1
          }

          assertTrue(
            kinds(one) == kinds(drip),
            kinds(one) == List(
              "Head(POST,2)",
              "ChunkSize(5)",
              "Data(5)",
              "ChunkEnd",
              "ChunkSize(0)",
              "EndWithTrailers(0,0)",
            ),
          )
        },
        test("a poisoned message emits exactly one abort event with the fatal error") {
          val tight   = H1Limits.Default.copy(maxUndecodedBytes = 8)
          val sink    = new RecordingSink(tight)
          val decoder = new H1Decoder(tight, _ => BodyPolicy.Buffer).withBodySink(sink)

          val result = decoder.feed(
            wire("POST /big HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n9\r\n123456789\r\n0\r\n\r\n"),
          )

          val aborts = sink.recorded.collect { case H1BodyEvent.Abort(error) => error }
          assertTrue(
            result.isLeft,
            decoder.poisoned,
            aborts.length == 1,
            aborts.head.isInstanceOf[H1Error.BodyTooLarge],
            kinds(sink).last.startsWith("Abort(BodyTooLarge"),
          )
        },
        test("no event is emitted after the abort") {
          val sink    = new RecordingSink()
          val decoder = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(sink)

          decoder.feed(wire("GET / HTTP/1.1\r\nHost: x\r\nBad Header\r\n\r\n"))
          val afterPoison = sink.recorded.length
          decoder.feed(wire("GET / HTTP/1.1\r\nHost: x\r\n\r\n"))

          assertTrue(
            decoder.poisoned,
            afterPoison == 1,
            sink.recorded.length == afterPoison,
            kinds(sink) == List("Abort(InvalidMessage)"),
          )
        },
      ),
      suite("the default sink is total")(
        test("fixed bodies end exactly with their declared length") {
          val short = H1BodySink.assembling(H1Limits.Default)
          val exact = H1BodySink.assembling(H1Limits.Default)
          val zero  = H1BodySink.assembling(H1Limits.Default)
          short.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Content-Length" -> "5")))
          exact.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Content-Length" -> "5")))
          zero.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Content-Length" -> "0")))

          assertTrue(
            short.onEvent(H1BodyEvent.End) == List(
              H1BodyDecision.Fail(H1Error.InvalidMessage("body shorter than the declared Content-Length")),
            ),
            exact.onEvent(H1BodyEvent.Data(5)) == List(H1BodyDecision.Deliver(5), H1BodyDecision.End),
            zero.onEvent(H1BodyEvent.End) == List(H1BodyDecision.End),
          )
        },
        test("chunked bodies need a terminal chunk before they end") {
          val missing    = H1BodySink.assembling(H1Limits.Default)
          val terminated = H1BodySink.assembling(H1Limits.Default)
          missing.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")))
          terminated.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")))
          terminated.onEvent(H1BodyEvent.ChunkSize(0L))

          assertTrue(
            missing.onEvent(H1BodyEvent.End) ==
              List(H1BodyDecision.Fail(H1Error.InvalidMessage("chunked body ended without a terminal chunk"))),
            terminated.onEvent(H1BodyEvent.End) == List(H1BodyDecision.End),
            terminated.onEvent(H1BodyEvent.ChunkEnd) == List(H1BodyDecision.Continue),
            terminated.onEvent(H1BodyEvent.Abort(H1Error.InvalidMessage("gone"))) == Nil,
          )
        },
        test("illegal body events are refused instead of throwing") {
          val fixed   = H1BodySink.assembling(H1Limits.Default)
          fixed.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Content-Length" -> "5")))
          val chunked = H1BodySink.assembling(H1Limits.Default)
          chunked.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")))

          assertTrue(
            fixed.onEvent(H1BodyEvent.Data(-1)) ==
              List(H1BodyDecision.Fail(H1Error.InvalidMessage("negative body length"))),
            fixed.onEvent(H1BodyEvent.Data(6)) ==
              List(H1BodyDecision.Fail(H1Error.InvalidMessage("body exceeds the declared Content-Length"))),
            fixed.onEvent(H1BodyEvent.ChunkSize(1L)) ==
              List(H1BodyDecision.Fail(H1Error.InvalidMessage("unexpected chunk-size line"))),
            chunked.onEvent(H1BodyEvent.ChunkSize(-1L)) ==
              List(H1BodyDecision.Fail(H1Error.InvalidMessage("negative chunk size"))),
            chunked.onEvent(H1BodyEvent.ChunkSize(0L)) == List(H1BodyDecision.Continue),
            chunked.onEvent(H1BodyEvent.ChunkSize(1L)) ==
              List(H1BodyDecision.Fail(H1Error.InvalidMessage("chunk-size line after the terminal chunk"))),
          )
        },
        test("chunked data past the retention bound is refused at the data event") {
          val tight = H1Limits.Default.copy(maxUndecodedBytes = 8)
          val sink  = H1BodySink.assembling(tight)
          sink.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")))
          sink.onEvent(H1BodyEvent.ChunkSize(4L))

          assertTrue(
            sink.onEvent(H1BodyEvent.Data(9)) ==
              List(H1BodyDecision.Fail(H1Error.BodyTooLarge("chunked body exceeds the retention bound"))),
          )
        },
        test("trailer rules are enforced on the whole section") {
          val unannounced = H1BodySink.assembling(H1Limits.Default)
          unannounced.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")))
          unannounced.onEvent(H1BodyEvent.ChunkSize(0L))
          val announced   = H1BodySink.assembling(H1Limits.Default)
          announced.onEvent(
            H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "X-Sum")),
          )
          announced.onEvent(H1BodyEvent.ChunkSize(0L))
          val notChunked  = H1BodySink.assembling(H1Limits.Default)
          notChunked.onEvent(H1BodyEvent.Head("GET", headers("Host" -> "x")))

          assertTrue(
            notChunked.onEvent(H1BodyEvent.EndWithTrailers(Nil, 0)) ==
              List(H1BodyDecision.Fail(H1Error.AmbiguousFraming("trailers require a chunked terminal chunk"))),
            unannounced.onEvent(H1BodyEvent.EndWithTrailers(Nil, 0)) == List(H1BodyDecision.End),
            unannounced.onEvent(H1BodyEvent.EndWithTrailers(List(H1Header("X-Other", "1")), 10)) ==
              List(H1BodyDecision.Fail(H1Error.AmbiguousFraming("unannounced trailer field: 'X-Other'"))),
            unannounced.onEvent(H1BodyEvent.EndWithTrailers(List(H1Header("Content-Length", "1")), 18)) ==
              List(H1BodyDecision.Fail(H1Error.AmbiguousFraming("framing header inside trailers: 'Content-Length'"))),
            announced.onEvent(H1BodyEvent.EndWithTrailers(List(H1Header("X-Sum", "1")), 10)) ==
              List(H1BodyDecision.Trailers(List(H1Header("X-Sum", "1"))), H1BodyDecision.End),
          )
        },
        test("trailer section, count, name and value bounds are enforced") {
          val section = H1BodySink.assembling(H1Limits.Default.copy(maxTrailerSectionBytes = 8))
          section.onEvent(
            H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "A")),
          )
          section.onEvent(H1BodyEvent.ChunkSize(0L))
          val count   = H1BodySink.assembling(H1Limits.Default.copy(maxTrailerCount = 1))
          count.onEvent(
            H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "A, B")),
          )
          count.onEvent(H1BodyEvent.ChunkSize(0L))
          val name    = H1BodySink.assembling(H1Limits.Default.copy(maxHeaderNameLength = 2))
          name.onEvent(
            H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "AAA")),
          )
          name.onEvent(H1BodyEvent.ChunkSize(0L))
          val value   = H1BodySink.assembling(H1Limits.Default.copy(maxHeaderValueLength = 2))
          value.onEvent(
            H1BodyEvent.Head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "A")),
          )
          value.onEvent(H1BodyEvent.ChunkSize(0L))

          assertTrue(
            section.onEvent(H1BodyEvent.EndWithTrailers(Nil, 9)) ==
              List(H1BodyDecision.Fail(H1Error.TrailerSectionTooLarge("trailer section exceeds the bound"))),
            count.onEvent(H1BodyEvent.EndWithTrailers(List(H1Header("A", "1"), H1Header("B", "2")), 12)) ==
              List(H1BodyDecision.Fail(H1Error.TooManyTrailers("too many trailer fields"))),
            name.onEvent(H1BodyEvent.EndWithTrailers(List(H1Header("AAA", "1")), 9)) ==
              List(H1BodyDecision.Fail(H1Error.HeaderNameTooLong("trailer name exceeds the bound: 'AAA'"))),
            value.onEvent(H1BodyEvent.EndWithTrailers(List(H1Header("A", "123")), 10)) ==
              List(H1BodyDecision.Fail(H1Error.HeaderValueTooLong("trailer value exceeds the bound"))),
          )
        },
        test("a head with ambiguous framing or an illegal Expect is refused") {
          val framing = H1BodySink.assembling(H1Limits.Default)
          val expect  = H1BodySink.assembling(H1Limits.Default)

          assertTrue(
            framing
              .onEvent(
                H1BodyEvent.Head(
                  "POST",
                  headers("Host" -> "x", "Content-Length" -> "1", "Transfer-Encoding" -> "chunked"),
                ),
              )
              .exists {
                case H1BodyDecision.Fail(_: H1Error.AmbiguousFraming) => true
                case _                                                => false
              },
            expect.onEvent(H1BodyEvent.Head("POST", headers("Host" -> "x", "Expect" -> "nope"))) ==
              List(H1BodyDecision.Fail(H1Error.UnsupportedExpectation("unsupported Expect value: 'nope'"))),
            expect.onEvent(
              H1BodyEvent.Head("POST", headers("Host" -> "x", "Expect" -> "100-continue", "Content-Length" -> "5")),
            ) == List(H1BodyDecision.HeadAccepted(H1BodyFraming.Fixed(5L), expectContinue = true)),
          )
        },
      ),
      suite("the default sink is byte-identical to the pre-sink decoder")(
        test("identical requests, errors and scan counters for the framing corpus") {
          val corpus = List(
            "GET /hello HTTP/1.1\r\nHost: example.com\r\n\r\n",
            "POST /s HTTP/1.1\r\nHost: x\r\nContent-Length: 11\r\n\r\nhello world",
            "POST /u HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\na\r\nhello worl\r\n2\r\nd!\r\n0\r\nX-Sum: 9\r\n\r\n",
            "POST /z HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n",
            "GET / HTTP/1.1\r\nHost: x\r\n\r\nGET /b HTTP/1.1\r\nHost: x\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: x\r\nTrailer: X-Sum\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: x\r\nExpect: nope\r\nContent-Length: 5\r\n\r\nhello",
            "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\nhello\r\n0\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n5\r\nhelloXX0\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nX-Other: 1\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nContent-Length: 1\r\n\r\n",
          )

          val identical = corpus.map { raw =>
            val plain    = new H1Decoder()
            val sink     = new RecordingSink()
            val explicit = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(sink)
            val left     = plain.feed(wire(raw))
            val right    = explicit.feed(wire(raw))

            (left == right) &&
            plain.scannedBytes == explicit.scannedBytes &&
            plain.bufferedBytes == explicit.bufferedBytes &&
            plain.poisoned == explicit.poisoned
          }

          assertTrue(identical.forall(identity))
        },
        test("the Discard policy keeps the sink event sequence and scan work identical") {
          val raw      = "POST /d HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n"
          val buffered = new RecordingSink()
          val dropped  = new RecordingSink()
          val first    = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer).withBodySink(buffered)
          val second   = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Discard).withBodySink(dropped)

          val kept      = first.feed(wire(raw))
          val discarded = second.feed(wire(raw))

          assertTrue(
            kept.exists(_.head.body == wire("hello")),
            discarded.exists(_.head.body == emptyBody),
            first.scannedBytes == second.scannedBytes,
            kinds(buffered) == kinds(dropped),
          )
        },
      ),
    )

  private def wire(s: String): Chunk[Byte] =
    Chunk.fromArray(s.getBytes("ISO-8859-1"))

  private def headers(pairs: (String, String)*): H1Headers =
    H1Headers(pairs.map { case (name, value) => H1Header(name, value) }.toList)

  private val emptyBody: Chunk[Byte] = Chunk.empty
}
