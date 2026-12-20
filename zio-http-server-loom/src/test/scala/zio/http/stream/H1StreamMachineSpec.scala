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

package zio.http.stream

import zio._
import zio.test._

import zio.http.h1.{H1BodyFraming, H1Error, H1Framing, H1Header, H1Headers, H1Limits}

/**
 * Differential corpus for [[H1StreamMachine]].
 *
 * Each case is one H1 framing the current codec/transport distinguishes. The
 * expected phase, status and error class are the terminal values the engines
 * produce today (`H1Decoder` + `H1Transport`); head-only cases are also
 * cross-checked against [[H1Framing.resolve]] as an oracle.
 */
object H1StreamMachineSpec extends ZIOSpecDefault {

  private val limits = H1Limits.Default

  private def headers(pairs: (String, String)*): H1Headers =
    H1Headers(pairs.map { case (name, value) => H1Header(name, value) }.toList)

  private val hostOnly = headers("Host" -> "example.com")

  private def head(method: String, hs: H1Headers): In = In.H1Head(method, hs)

  private def run(events: List[In], machine: H1StreamMachine = new H1StreamMachine(limits)): (H1State, List[Out]) = {
    var state = machine.initial
    var out   = List.empty[Out]
    val it    = events.iterator
    while (it.hasNext) {
      val transition = machine.onFrame(state, it.next())
      state = transition.state
      out = out ++ transition.out
    }
    (state, out)
  }

  private def error(state: H1State): Option[H1Error] =
    state.failure.flatMap(_.h1Error)

  private def isFailedWith(state: H1State, expected: Class[?]): Boolean =
    error(state).exists(expected.isInstance)

  private val zeroRetention: H1Limits = limits.copy(maxUndecodedBytes = 16)

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1StreamMachineSpec")(
      suite("bodyless requests")(
        test("a GET without a body ends at the head and emits END_STREAM") {
          val (state, out) = run(List(head("GET", hostOnly)))
          assertTrue(
            state.phase == Phase.HalfClosedRemote,
            state.bodyBytes == 0L,
            out == List(Out.EndStream),
            new H1StreamMachine().demand(state) == 0,
          )
        },
        test("an explicit Content-Length of zero also ends at the head") {
          val (state, out) = run(List(head("POST", headers("Host" -> "x", "Content-Length" -> "0"))))
          assertTrue(state.phase == Phase.HalfClosedRemote, out == List(Out.EndStream))
        },
        test("HEAD is framing-identical to GET on the request side") {
          val (state, out) = run(List(head("HEAD", hostOnly)))
          assertTrue(state.phase == Phase.HalfClosedRemote, out == List(Out.EndStream))
        },
      ),
      suite("Content-Length framing")(
        test("a split fixed body delivers each slice and ends when remaining hits zero") {
          val (state, out) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Content-Length" -> "5")),
                In.Data(2),
                In.Data(3),
              ),
            )
          assertTrue(
            state.phase == Phase.HalfClosedRemote,
            state.bodyBytes == 5L,
            out == List(Out.Deliver(2), Out.Deliver(3), Out.EndStream),
          )
        },
        test("more bytes than Content-Length is malformed and answers 400") {
          val (state, out) =
            run(List(head("POST", headers("Host" -> "x", "Content-Length" -> "5")), In.Data(6)))
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.InvalidMessage]),
            out == List(Out.Respond(400), Out.CloseConnection),
            state.failure.exists(_.h1Status == 400),
          )
        },
        test("fewer bytes than Content-Length is malformed at end-of-message") {
          val (state, out) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Content-Length" -> "5")),
                In.Data(2),
                In.End,
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.InvalidMessage]),
            out == List(Out.Deliver(2), Out.Respond(400), Out.CloseConnection),
          )
        },
        test("a declared Content-Length past the retention bound is 413 at the head") {
          val hs           = headers("Host" -> "x", "Content-Length" -> "2000000")
          val (state, out) = run(List(head("POST", hs)))
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.BodyTooLarge]),
            out == List(Out.Respond(413), Out.CloseConnection),
            H1Framing
              .resolve(hs, limits, isResponse = false, statusCode = 0, requestMethod = "POST")
              .left
              .exists(
                _.isInstanceOf[H1Error.BodyTooLarge],
              ),
          )
        },
        test("demand is the remaining fixed body, capped per read") {
          val machine = new H1StreamMachine()
          val opened  =
            machine.onFrame(machine.initial, head("POST", headers("Host" -> "x", "Content-Length" -> "500000"))).state
          val after   = machine.onFrame(opened, In.Data(65536)).state
          assertTrue(machine.demand(opened) == 65536, machine.demand(after) == 65536)
        },
      ),
      suite("chunked framing")(
        test("chunks deliver de-framed bytes and the terminal chunk ends the message") {
          val (state, out) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(5),
                In.Data(5),
                In.ChunkEnd,
                In.ChunkSize(0),
                In.EndWithTrailers(Nil, 0),
              ),
            )
          assertTrue(
            state.phase == Phase.HalfClosedRemote,
            state.bodyBytes == 5L,
            out == List(Out.Deliver(5), Out.EndStream),
          )
        },
        test("an announced trailer is delivered before END_STREAM") {
          val trailers     = List(H1Header("X-Sum", "1"))
          val (state, out) =
            run(
              List(
                head(
                  "POST",
                  headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "X-Sum"),
                ),
                In.ChunkSize(0),
                In.EndWithTrailers(trailers, 10),
              ),
            )
          assertTrue(
            state.phase == Phase.HalfClosedRemote,
            out == List(Out.Trailers(trailers), Out.EndStream),
          )
        },
        test("an unannounced trailer is ambiguous framing (400)") {
          val (state, out) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(0),
                In.EndWithTrailers(List(H1Header("X-Sum", "1")), 10),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.AmbiguousFraming]),
            out == List(Out.Respond(400), Out.CloseConnection),
          )
        },
        test("a Content-Length trailer is ambiguous framing (400)") {
          val (state, _) =
            run(
              List(
                head(
                  "POST",
                  headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "Content-Length"),
                ),
                In.ChunkSize(0),
                In.EndWithTrailers(List(H1Header("Content-Length", "5")), 19),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.AmbiguousFraming]),
          )
        },
        test("a chunk-size line past the retention bound is 413") {
          val (state, out) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(limits.maxUndecodedBytes.toLong + 1L),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.BodyTooLarge]),
            out == List(Out.Respond(413), Out.CloseConnection),
          )
        },
        test("cumulative chunked bytes past the retention bound are 413") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(limits.maxUndecodedBytes.toLong),
                In.Data(limits.maxUndecodedBytes),
                In.ChunkEnd,
                In.ChunkSize(1),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.BodyTooLarge]),
          )
        },
        test("chunk data shorter than the size line is malformed") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(5),
                In.Data(4),
                In.ChunkEnd,
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.InvalidMessage]),
          )
        },
        test("a chunk may be delivered in multiple data slices") {
          val (state, out) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(5),
                In.Data(2),
                In.Data(3),
                In.ChunkEnd,
                In.ChunkSize(0),
                In.EndWithTrailers(Nil, 0),
              ),
            )
          assertTrue(
            state.phase == Phase.HalfClosedRemote,
            out.contains(Out.Deliver(2)),
            out.contains(Out.Deliver(3)),
          )
        },
        test("a chunk terminator without a chunk is malformed") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkEnd,
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.InvalidMessage]),
          )
        },
        test("a second terminal chunk is malformed") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(0),
                In.ChunkSize(0),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.InvalidMessage]),
          )
        },
        test("a chunk terminator after the terminal chunk is malformed") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(0),
                In.ChunkEnd,
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.InvalidMessage]),
          )
        },
        test("trailers without chunked framing are ambiguous framing") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Content-Length" -> "0")),
                In.EndWithTrailers(List(H1Header("X-Sum", "1")), 10),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.AmbiguousFraming]),
          )
        },
        test("a trailer section past its byte bound is rejected") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(0),
                In.EndWithTrailers(Nil, limits.maxTrailerSectionBytes + 1),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.TrailerSectionTooLarge]),
          )
        },
        test("too many trailer fields are rejected") {
          val trailers   = List.fill(limits.maxTrailerCount + 1)(H1Header("X-Sum", "1"))
          val (state, _) =
            run(
              List(
                head(
                  "POST",
                  headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "X-Sum"),
                ),
                In.ChunkSize(0),
                In.EndWithTrailers(trailers, 0),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.TooManyTrailers]),
          )
        },
        test("an over-long trailer name is rejected") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(0),
                In.EndWithTrailers(List(H1Header("X" + ("a" * 300), "1")), 0),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.HeaderNameTooLong]),
          )
        },
        test("an over-long trailer value is rejected") {
          val (state, _) =
            run(
              List(
                head(
                  "POST",
                  headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "X-Big"),
                ),
                In.ChunkSize(0),
                In.EndWithTrailers(List(H1Header("X-Big", "a" * 9000)), 0),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.HeaderValueTooLong]),
          )
        },
      ),
      suite("framing rejection parity with H1Framing.resolve")(
        test("Transfer-Encoding plus Content-Length is rejected by both") {
          val hs           = headers("Host" -> "x", "Content-Length" -> "4", "Transfer-Encoding" -> "chunked")
          val (state, out) = run(List(head("POST", hs)))
          assertTrue(
            isFailedWith(state, classOf[H1Error.AmbiguousFraming]),
            out == List(Out.Respond(400), Out.CloseConnection),
            H1Framing.resolve(hs, limits, isResponse = false, statusCode = 0, requestMethod = "POST").isLeft,
          )
        },
        test("duplicate identical Content-Length is rejected by both") {
          val hs         = headers("Host" -> "x", "Content-Length" -> "5", "Content-Length" -> "5")
          val (state, _) = run(List(head("POST", hs)))
          assertTrue(
            isFailedWith(state, classOf[H1Error.AmbiguousFraming]),
            H1Framing
              .resolve(hs, limits, isResponse = false, statusCode = 0, requestMethod = "POST")
              .left
              .exists(
                _.isInstanceOf[H1Error.AmbiguousFraming],
              ),
          )
        },
        test("Trailer without chunked is rejected by both") {
          val hs         = headers("Host" -> "x", "Trailer" -> "X-Sum")
          val (state, _) = run(List(head("POST", hs)))
          assertTrue(
            isFailedWith(state, classOf[H1Error.AmbiguousFraming]),
            H1Framing.resolve(hs, limits, isResponse = false, statusCode = 0, requestMethod = "POST").isLeft,
          )
        },
        test("an unsupported transfer coding is rejected by both") {
          val hs         = headers("Host" -> "x", "Transfer-Encoding" -> "gzip")
          val (state, _) = run(List(head("POST", hs)))
          assertTrue(
            isFailedWith(state, classOf[H1Error.AmbiguousFraming]),
            H1Framing.resolve(hs, limits, isResponse = false, statusCode = 0, requestMethod = "POST").isLeft,
          )
        },
      ),
      suite("Expect: 100-continue")(
        test("a legal expectation with a pending body emits 100 before the body") {
          val (state, out) =
            run(
              List(
                head(
                  "POST",
                  headers("Host" -> "x", "Content-Length" -> "5", "Expect" -> "100-continue"),
                ),
              ),
            )
          assertTrue(state.phase == Phase.Open, out == List(Out.Continue100))
        },
        test("a bodyless request does not get 100 Continue") {
          val (state, out) =
            run(
              List(
                head("GET", headers("Host" -> "x", "Expect" -> "100-continue")),
              ),
            )
          assertTrue(state.phase == Phase.HalfClosedRemote, out == List(Out.EndStream))
        },
        test("an unsupported expectation answers 417") {
          val (state, out) =
            run(
              List(
                head(
                  "POST",
                  headers("Host" -> "x", "Content-Length" -> "5", "Expect" -> "gzip"),
                ),
              ),
            )
          assertTrue(
            state.phase == Phase.Failed,
            isFailedWith(state, classOf[H1Error.UnsupportedExpectation]),
            out == List(Out.Respond(417), Out.CloseConnection),
          )
        },
      ),
      suite("abort and EOF")(
        test("an abort mid-body closes quietly with no error response") {
          val (state, out) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Content-Length" -> "5")),
                In.Data(2),
                In.Abort,
              ),
            )
          assertTrue(
            state.phase == Phase.Closed,
            state.failure.isEmpty,
            out == List(Out.Deliver(2), Out.CloseConnection),
          )
        },
        test("EOF mid-chunk closes quietly with no error response") {
          val (state, _) =
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                In.ChunkSize(5),
                In.Data(5),
                In.Eof,
              ),
            )
          assertTrue(state.phase == Phase.Closed, state.failure.isEmpty)
        },
        test("close is idempotent: every event after abort is absorbed") {
          val machine = new H1StreamMachine()
          val closed  =
            machine.onFrame(machine.initial, In.Abort).state
          val events  = List[In](
            In.Data(1),
            In.ChunkSize(1),
            In.ChunkEnd,
            In.End,
            In.EndWithTrailers(Nil, 0),
            In.WindowUpdate(1),
            In.GoAway(0),
            In.Abort,
            In.Eof,
          )
          val results = events.map(event => machine.onFrame(closed, event))
          assertTrue(
            machine.isClosed(closed),
            results.forall(result => result.state == closed && result.out.isEmpty),
          )
        },
      ),
      suite("demand")(
        test("chunked demand follows the current chunk, then the line bound") {
          val machine = new H1StreamMachine()
          val open    =
            machine
              .onFrame(machine.initial, head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")))
              .state
          val inChunk = machine.onFrame(open, In.ChunkSize(100)).state
          val between = machine.onFrame(inChunk, In.Data(100)).state
          assertTrue(
            machine.demand(open) == 65536,
            machine.demand(inChunk) == 100,
            machine.demand(between) == 65536,
            machine.demand(machine.onFrame(between, In.ChunkSize(0)).state) == 0,
          )
        },
        test("zero retention still allows an empty body") {
          val machine = new H1StreamMachine(zeroRetention)
          val state   = machine.onFrame(machine.initial, head("GET", hostOnly)).state
          assertTrue(machine.demand(state) == 0)
        },
      ),
      suite("local completion")(
        test("onLocalEnd closes the implicit H1 stream") {
          val machine = new H1StreamMachine()
          val done    = machine.onLocalEnd(machine.initial)
          assertTrue(machine.isClosed(done.state), done.out.isEmpty)
        },
        test("the framing oracle reports the same framing as the machine") {
          val hs      = headers("Host" -> "x", "Content-Length" -> "12")
          val machine = new H1StreamMachine()
          val state   = machine.onFrame(machine.initial, head("POST", hs)).state
          assertTrue(
            state.framing == H1BodyFraming.Fixed(12L),
            H1Framing.resolve(hs, limits, isResponse = false, statusCode = 0, requestMethod = "POST") == Right(
              H1BodyFraming.Fixed(12L),
            ),
          )
        },
      ),
    )
}
