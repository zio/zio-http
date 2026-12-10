package zio.http.h1

import zio.test._

import zio.http.h2.H2Error
import zio.http.stream.{H1State, H1StreamMachine, In, Out, Phase, StreamError, Transition}

/**
 * Pins the [[H1MachineSink]] seam between the codec's body events and the pure
 * `H1StreamMachine`: the event -> `In` mapping is total and 1:1 (one machine
 * input per event), the `Out` -> decision mapping is total, and a decoded
 * message round-trips event -> `In` -> `Out` -> decision with the framing
 * verdict the frozen `H1StreamMachineSpec` pins.
 */
object H1MachineSinkAdapterSpec extends ZIOSpecDefault {

  private val limits = H1Limits.Default

  private def headers(pairs: (String, String)*): H1Headers =
    H1Headers(pairs.map { case (name, value) => H1Header(name, value) }.toList)

  private def host: H1Headers = headers("Host" -> "x")

  private def head(method: String, hs: H1Headers = host): H1BodyEvent =
    H1BodyEvent.Head(method, hs)

  private def run(
    events: List[H1BodyEvent],
    sink: H1MachineSink = new H1MachineSink(limits),
  ): List[List[H1BodyDecision]] =
    events.map(sink.onEvent)

  private def flatten(decisions: List[List[H1BodyDecision]]): List[H1BodyDecision] =
    decisions.flatten

  private def failures(decisions: List[H1BodyDecision]): List[H1Error] =
    decisions.collect { case H1BodyDecision.Fail(error) => error }

  private def transition(out: Out, failure: Option[StreamError] = None): Transition[H1State, Out] =
    Transition(H1State.initial.copy(failure = failure), List(out))

  override def spec =
    suite("H1MachineSinkAdapterSpec")(
      suite("event -> In is total and 1:1")(
        test("every body event maps to exactly one machine input") {
          val cases: List[(H1BodyEvent, In)] = List(
            head("POST", headers("Host" -> "x", "Content-Length" -> "5")) -> In.H1Head(
              "POST",
              headers("Host" -> "x", "Content-Length" -> "5"),
            ),
            H1BodyEvent.ChunkSize(7L)                                     -> In.ChunkSize(7L),
            H1BodyEvent.Data(7)                                           -> In.Data(7),
            H1BodyEvent.ChunkEnd                                          -> In.ChunkEnd,
            H1BodyEvent.EndWithTrailers(List(H1Header("X-A", "1")), 8)    -> In.EndWithTrailers(
              List(H1Header("X-A", "1")),
              8,
            ),
            H1BodyEvent.End                                               -> In.End,
            H1BodyEvent.Abort(H1Error.InvalidMessage("boom"))             -> In.Abort,
          )

          assertTrue(cases.forall { case (event, expected) => H1MachineSink.toIn(event) == expected })
        },
      ),
      suite("Out -> decision is total")(
        test("every machine effect maps to at most one decision") {
          val failure                                  = Some(StreamError.H1(H1Error.BodyTooLarge()))
          val cases: List[(Out, List[H1BodyDecision])] = List(
            Out.Continue100                          -> List(H1BodyDecision.Continue100),
            Out.Deliver(3)                           -> List(H1BodyDecision.Deliver(3)),
            Out.Trailers(List(H1Header("X-A", "1"))) -> List(
              H1BodyDecision.Trailers(List(H1Header("X-A", "1"))),
            ),
            Out.EndStream                            -> List(H1BodyDecision.End),
            Out.Respond(413)                         -> List(H1BodyDecision.Fail(H1Error.BodyTooLarge())),
            Out.CloseConnection                      -> Nil,
            Out.ResetStream(H2Error.Code.NO_ERROR)   -> Nil,
            Out.WindowUpdate(1)                      -> Nil,
            Out.GoAway(0, H2Error.Code.NO_ERROR)     -> Nil,
          )

          assertTrue(
            cases.forall { case (out, expected) =>
              H1MachineSink.toDecisions(H1BodyEvent.End, transition(out, failure)) == expected
            },
            H1MachineSink.toDecisions(H1BodyEvent.End, transition(Out.Respond(400), None)) == Nil,
          )
        },
      ),
      suite("event -> In -> Out -> decision round-trips")(
        test("a bodyless head is accepted with empty framing and ends the message") {
          val sink      = new H1MachineSink(limits)
          val decisions = sink.onEvent(head("GET"))

          assertTrue(
            decisions == List(
              H1BodyDecision.HeadAccepted(H1BodyFraming.Empty, expectContinue = false),
              H1BodyDecision.End,
            ),
            sink.out == List(Out.EndStream),
            sink.demand == 0,
            sink.phase == Phase.HalfClosedRemote,
            sink.failure.isEmpty,
          )
        },
        test("a fixed body delivers its byte count and ends exactly once") {
          val sink      = new H1MachineSink(limits)
          val decisions = flatten(
            run(
              List(
                head("POST", headers("Host" -> "x", "Content-Length" -> "5")),
                H1BodyEvent.Data(5),
              ),
              sink,
            ),
          )

          assertTrue(
            decisions.head == H1BodyDecision.HeadAccepted(H1BodyFraming.Fixed(5L), expectContinue = false),
            decisions.contains(H1BodyDecision.Deliver(5)),
            decisions.count(_ == H1BodyDecision.End) == 1,
            sink.failure.isEmpty,
            sink.phase == Phase.HalfClosedRemote,
          )
        },
        test("a chunked body with trailers delivers the trailer decision once") {
          val sink      = new H1MachineSink(limits)
          val trailer   = List(H1Header("X-Sum", "5"))
          val decisions = flatten(
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked", "Trailer" -> "X-Sum")),
                H1BodyEvent.ChunkSize(5L),
                H1BodyEvent.Data(5),
                H1BodyEvent.ChunkEnd,
                H1BodyEvent.ChunkSize(0L),
                H1BodyEvent.EndWithTrailers(trailer, 10),
              ),
              sink,
            ),
          )

          assertTrue(
            decisions.head == H1BodyDecision.HeadAccepted(H1BodyFraming.Chunked, expectContinue = false),
            decisions.contains(H1BodyDecision.Deliver(5)),
            decisions.contains(H1BodyDecision.Trailers(trailer)),
            decisions.count(_ == H1BodyDecision.End) == 1,
            sink.failure.isEmpty,
          )
        },
        test("a zero-length fixed body is accepted and its Data(0) event is a no-op") {
          val sink    = new H1MachineSink(limits)
          val decided =
            run(List(head("POST", headers("Host" -> "x", "Content-Length" -> "0")), H1BodyEvent.Data(0)), sink)

          assertTrue(
            decided.head.head == H1BodyDecision.HeadAccepted(H1BodyFraming.Fixed(0L), expectContinue = false),
            decided.head.contains(H1BodyDecision.End),
            decided(1) == Nil,
            sink.failure.isEmpty,
          )
        },
        test("an Expect: 100-continue head answers the interim before any body byte") {
          val sink      = new H1MachineSink(limits)
          val decisions =
            sink.onEvent(head("POST", headers("Host" -> "x", "Expect" -> "100-continue", "Content-Length" -> "5")))

          assertTrue(
            decisions.head == H1BodyDecision.HeadAccepted(H1BodyFraming.Fixed(5L), expectContinue = true),
            decisions.contains(H1BodyDecision.Continue100),
            sink.demand == 5,
          )
        },
        test("the machine's connector body cap rejects an oversize declared body at the head") {
          val sink      = new H1MachineSink(limits, maxBodyBytes = 8L)
          val decisions =
            sink.onEvent(head("POST", headers("Host" -> "x", "Expect" -> "100-continue", "Content-Length" -> "100")))

          assertTrue(
            decisions == List(
              H1BodyDecision.Fail(H1Error.BodyTooLarge("Content-Length 100 exceeds maxRequestBodySize")),
            ),
            !decisions.contains(H1BodyDecision.Continue100),
            sink.failure.contains(H1Error.BodyTooLarge("Content-Length 100 exceeds maxRequestBodySize")),
            sink.out == List(Out.Respond(413), Out.CloseConnection),
            H1MachineSink.statusOf(H1Error.BodyTooLarge()) == 413,
          )
        },
        test("a chunk-data length that disagrees with its size line poisons with 400") {
          val sink      = new H1MachineSink(limits)
          val decisions = flatten(
            run(
              List(
                head("POST", headers("Host" -> "x", "Transfer-Encoding" -> "chunked")),
                H1BodyEvent.ChunkSize(5L),
                H1BodyEvent.Data(4),
              ),
              sink,
            ),
          )

          assertTrue(
            failures(decisions).exists(_.isInstanceOf[H1Error.InvalidMessage]),
            H1MachineSink.statusOf(failures(decisions).head) == 400,
            sink.phase == Phase.Failed,
          )
        },
        test("the smuggling corpus head shapes fail through the machine with the same error class") {
          val shapes: List[(H1Headers, Class[?])] = List(
            headers("Host" -> "x", "Content-Length" -> "2", "Transfer-Encoding" -> "chunked") -> classOf[
              H1Error.AmbiguousFraming,
            ],
            headers("Host" -> "x", "Content-Length" -> "2", "Content-Length" -> "2")          -> classOf[
              H1Error.AmbiguousFraming,
            ],
            headers("Host" -> "x", "Transfer-Encoding" -> "gzip")               -> classOf[H1Error.AmbiguousFraming],
            headers("Host" -> "x", "Trailer" -> "X")                            -> classOf[H1Error.AmbiguousFraming],
            headers("Host" -> "x", "Content-Length" -> "2000000")               -> classOf[H1Error.BodyTooLarge],
            headers("Host" -> "x", "Expect" -> "nope", "Content-Length" -> "1") -> classOf[
              H1Error.UnsupportedExpectation,
            ],
          )

          val outcomes = shapes.map { case (hs, expected) =>
            val sink    = new H1MachineSink(limits)
            val decided = sink.onEvent(head("POST", hs))
            val error   = failures(decided).headOption
            error.exists(expected.isInstance) &&
            sink.phase == Phase.Failed &&
            sink.out == List(Out.Respond(H1MachineSink.statusOf(error.get)), Out.CloseConnection)
          }

          assertTrue(outcomes.forall(identity))
        },
        test("a fresh head resets the machine, so keep-alive messages cannot leak state") {
          val sink        = new H1MachineSink(limits)
          val first       = sink.onEvent(head("POST", headers("Host" -> "x", "Content-Length" -> "5")))
          sink.onEvent(H1BodyEvent.Data(5))
          val afterFirst  = sink.phase
          val second      = sink.onEvent(head("GET"))
          val afterSecond = sink.phase

          assertTrue(
            first.head == H1BodyDecision.HeadAccepted(H1BodyFraming.Fixed(5L), expectContinue = false),
            afterFirst == Phase.HalfClosedRemote,
            second.head == H1BodyDecision.HeadAccepted(H1BodyFraming.Empty, expectContinue = false),
            afterSecond == Phase.HalfClosedRemote,
          )
        },
      ),
    )
}
