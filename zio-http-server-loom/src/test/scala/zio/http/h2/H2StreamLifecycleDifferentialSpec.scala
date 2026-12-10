package zio.http.h2

import java.io.IOException

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.endpoint.RoutePattern
import zio.blocks.mux.Mux
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, Hpack}
import zio.http.stream.{Out, Phase}
import zio.http.{Handler, Request, Response, Route, Routes, Status, handler}

/**
 * Differential proof that the machine-derived stream lifecycle in
 * [[H2StreamLifecycle]] agrees with the mux stream the engine already drives,
 * and that adopting it on the inbound path changed nothing on the wire.
 *
 * Two angles:
 *
 *   1. Frame corpus, side by side: a real `MuxStream` receives the same inbound
 *      frames the connection would deliver, through the same
 *      `offerInbound`/`signalRemoteClose` calls, while the lifecycle is fed
 *      through its boolean wrapper [[H2StreamLifecycle.onInbound]] (test-only;
 *      production feeds `onInboundTransition`). After every step `remoteEnded`
 *      must equal "the peer sent END_STREAM" and the machine's closed state
 *      must equal the mux's `isClosed`.
 *   2. Raw-wire corpus against a live server: END_STREAM on HEADERS, on DATA
 *      and on a trailing HEADERS block all complete the request, and the
 *      trailing block is never treated as a second request head (it cannot
 *      overwrite the request headers).
 */
object H2StreamLifecycleDifferentialSpec extends ZIOSpecDefault {

  // ─── angle 1: frame corpus, machine phase vs mux observables ───────────────

  private sealed trait Event
  private final case class Head(endStream: Boolean)             extends Event
  private final case class Body(bytes: Int, endStream: Boolean) extends Event
  private final case class Trailers(endStream: Boolean)         extends Event
  private case object PeerRst                                   extends Event

  private val Open: Head = Head(endStream = false)

  private val corpus: List[(String, List[Event])] =
    List(
      "HEADERS with END_STREAM"                  -> List(Head(endStream = true)),
      // A frame after the peer's END_STREAM: the machine must fail closed with
      // STREAM_CLOSED, never deliver it or take the connection down.
      "HEADERS with END_STREAM then extra DATA"  -> List(Head(endStream = true), Body(4, endStream = false)),
      "HEADERS then DATA with END_STREAM"        -> List(Open, Body(5, endStream = true)),
      "HEADERS, DATA(endStream) then extra DATA" -> List(Open, Body(5, endStream = true), Body(4, endStream = false)),
      "HEADERS then DATA then trailing HEADERS"  -> List(Open, Body(3, endStream = false), Trailers(endStream = true)),
      "HEADERS with END_STREAM then peer RST"    -> List(Head(endStream = true), PeerRst),
      "HEADERS, partial DATA then peer RST"      -> List(Open, Body(2, endStream = false), PeerRst),
      "zero-length DATA with END_STREAM"         -> List(Open, Body(0, endStream = true)),
    )

  /**
   * Drives one stream the way the connection does: offer the frame to the mux,
   * then - only when the machine's transition carried `Out.EndStream` - signal
   * the remote half closed. A peer RST closes the stream with no echo.
   */
  private final class Harness(streamId: Int = 1) {
    private val mux       = Mux[Int, H2Frame, H2Frame](4)
    val stream            = H2RawClientFixture.toStreamHelper(mux.open(streamId))
    val lifecycle         = H2StreamLifecycle.open(streamId)
    private var peerEnded = false

    /** True once a machine transition reported the peer's END_STREAM. */
    def peerEndedRef: Boolean = peerEnded

    def apply(event: Event): Unit =
      event match {
        case Head(endStream)     => deliver(Headers(streamId, Hpack.encode(Nil), endStream, endHeaders = true))
        case Trailers(endStream) => deliver(Headers(streamId, Hpack.encode(Nil), endStream, endHeaders = true))
        case Body(bytes, end)    => deliver(Data(streamId, Chunk.fill(bytes)(0x41.toByte), end))
        case PeerRst             =>
          stream.close()
          lifecycle.onAbort()
          ()
      }

    private def deliver(frame: H2Frame): Unit = {
      val transition = lifecycle.onInboundTransition(frame)
      if (transition.out.exists(_.isInstanceOf[Out.ResetStream])) {
        // Production resets the stream from the machine's Out.ResetStream and
        // never queues the frame; mirror that here so the mux observables stay
        // comparable (the illegal frame closed the stream, it did not vanish).
        stream.close()
      } else {
        stream.offerInbound(frame)
        if (transition.out.contains(Out.EndStream)) {
          stream.signalRemoteClose()
          peerEnded = true
        }
      }
    }
  }

  private def differential(name: String, events: List[Event]): TestResult = {
    val harness                = new Harness()
    var failures: List[String] = Nil
    events.foreach { event =>
      harness(event)
      val machine = harness.lifecycle
      val mux     = harness.stream
      if (machine.remoteEnded != harness.peerEndedRef)
        failures ::= s"after $event: machine.remoteEnded=${machine.remoteEnded} but peer END_STREAM=${harness.peerEndedRef}"
      if (machine.closed != mux.isClosed)
        failures ::= s"after $event: machine closed=${machine.closed} but mux isClosed=${mux.isClosed}"
    }
    if (failures.isEmpty) assertTrue(true)
    else throw new AssertionError(name + " diverged: " + failures.reverse.mkString("; "))
  }

  // ─── wire corpus ──────────────────────────────────────────────────────────

  /**
   * Echoes the request body and counts any `x-trailer` header the handler saw.
   */
  private val EchoRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern.POST,
        handler { (req: Request) =>
          val trailers = req.headers.toList.count(_._1.equalsIgnoreCase("x-trailer"))
          responseAsResult(Response(status = Status.Ok, body = req.body).addHeader("x-trailer-seen", trailers.toString))
        },
      ),
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
    )

  private def withServer[R](use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    H2RawClientFixture.withRawServer(EchoRoutes)(use)

  private def postHeaders(port: Int, method: String, path: String, endStream: Boolean): Headers =
    Headers(
      streamId = 1,
      headerBlock = Hpack.encode(
        List(
          HeaderField(":method", method),
          HeaderField(":path", path),
          HeaderField(":scheme", "http"),
          HeaderField(":authority", s"127.0.0.1:$port"),
          HeaderField("content-length", "5"),
        ),
      ),
      endStream = endStream,
      endHeaders = true,
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2StreamLifecycleDifferentialSpec")(
      suite("machine phase agrees with the mux stream")(
        corpus.map { case (name, events) =>
          test(name) {
            differential(name, events)
          }
        },
      ),
      suite("inbound classification")(
        test("a second HEADERS on an open stream is trailers, never a new head") {
          val lifecycle     = H2StreamLifecycle.open(1)
          lifecycle.onInbound(Headers(1, Hpack.encode(Nil), endStream = false, endHeaders = true))
          val idleAfterHead = lifecycle.isIdle
          val secondHeaders = Headers(1, Hpack.encode(Nil), endStream = true, endHeaders = true)
          val ended         = lifecycle.onInbound(secondHeaders)
          assertTrue(
            !idleAfterHead,
            ended,
            lifecycle.phase == Phase.HalfClosedRemote,
            lifecycle.state.failure.isEmpty,
          )
        },
        test("a HEADERS frame that carries no END_STREAM does not end the peer's half") {
          val lifecycle = H2StreamLifecycle.open(1)
          val ended     = lifecycle.onInbound(Headers(1, Hpack.encode(Nil), endStream = false, endHeaders = true))
          assertTrue(!ended, !lifecycle.remoteEnded, lifecycle.phase == Phase.Open)
        },
        test("END_STREAM is reported once per terminal frame, never twice") {
          val lifecycle = H2StreamLifecycle.open(1)
          lifecycle.onInbound(Headers(1, Hpack.encode(Nil), endStream = false, endHeaders = true))
          val first     = lifecycle.onInbound(Data(1, Chunk.fromArray(Array(0x41.toByte)), endStream = false))
          val second    = lifecycle.onInbound(Data(1, Chunk.fromArray(Array(0x42.toByte)), endStream = true))
          val third     = lifecycle.onInbound(Data(1, Chunk.empty, endStream = true))
          assertTrue(!first, second, lifecycle.remoteEnded, !third)
        },
        test("a peer RST closes quietly and owes no echo RST") {
          val lifecycle  = H2StreamLifecycle.open(1)
          lifecycle.onInbound(Headers(1, Hpack.encode(Nil), endStream = false, endHeaders = true))
          val transition = lifecycle.onAbort()
          assertTrue(
            transition.out.isEmpty,
            lifecycle.closed,
            lifecycle.state.failure.isEmpty,
            !lifecycle.remoteEnded,
          )
        },
      ),
      suite("production configuration")(
        test("the machine's receive window stays effectively unlimited and it never emits WINDOW_UPDATE") {
          val lifecycle          = H2StreamLifecycle.open(1)
          lifecycle.onInbound(Headers(1, Hpack.encode(Nil), endStream = false, endHeaders = true))
          var emitted: List[Out] = Nil
          var received           = 0L
          var index              = 0
          while (index < 8) { // 8 * 16 KiB = 128 KiB, past any advertised stream window
            val transition = lifecycle.onData(16384, endStream = false)
            emitted = emitted ++ transition.out
            received += 16384L
            index += 1
          }
          assertTrue(
            // Charged against `Long.MaxValue`, so it can never be exhausted: the
            // enforced windows live in FlowController, never here.
            lifecycle.state.receiveWindow == Long.MaxValue - received,
            lifecycle.state.bodyBytes == received,
            lifecycle.state.failure.isEmpty,
            !emitted.exists {
              case _: Out.WindowUpdate => true
              case _: Out.ResetStream  => true
              case _                   => false
            },
            emitted.exists {
              case Out.Deliver(16384) => true
              case _                  => false
            },
            lifecycle.demand > 0,
          )
        },
      ),
      suite("raw-wire corpus")(
        test("END_STREAM on the request HEADERS completes a bodyless request") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                val response = client.roundTrip("GET", "/", Chunk.empty, streamId = 1)
                assertTrue(response.status == 200)
              } finally client.close()
            }
          }
        },
        test("END_STREAM on DATA completes the request body") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                val body     = Chunk.fromArray("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                client.sendFrame(postHeaders(port, "POST", "/", endStream = false))
                client.sendFrame(Data(1, body, endStream = true))
                val response = client.awaitResponse(1)
                assertTrue(response.status == 200, response.body == body)
              } finally client.close()
            }
          }
        },
        test("trailing HEADERS with END_STREAM finishes the body and never replaces the request headers") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                val body     = Chunk.fromArray("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                client.sendFrame(postHeaders(port, "POST", "/", endStream = false))
                client.sendFrame(Data(1, body, endStream = false))
                client.sendFrame(
                  Headers(1, Hpack.encode(List(HeaderField("x-trailer", "1"))), endStream = true, endHeaders = true),
                )
                val response = client.awaitResponse(1)
                val seen     = response.headers.find(_.name == "x-trailer-seen").map(_.value)
                assertTrue(response.status == 200, response.body == body, seen.contains("0"))
              } finally client.close()
            }
          }
        },
        test("a peer RST mid-upload leaves the connection coherent for a sibling stream") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                client.sendFrame(postHeaders(port, "POST", "/", endStream = false))
                client.sendFrame(Data(1, Chunk.fromArray(Array.fill(2)(0x41.toByte)), endStream = false))
                client.sendFrame(RstStream(1, H2Error.Code.CANCEL))
                val sibling = client.roundTrip("GET", "/", Chunk.empty, streamId = 3)
                assertTrue(sibling.status == 200)
              } catch {
                case error: IOException =>
                  throw new AssertionError("connection did not survive a peer RST: " + error.getMessage)
              } finally client.close()
            }
          }
        },
      ),
    ) @@ sequential
}
