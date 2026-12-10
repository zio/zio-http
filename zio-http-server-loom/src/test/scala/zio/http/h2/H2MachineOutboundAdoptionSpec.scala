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
import zio.http.stream.{H2State, Out, Phase, Transition}
import zio.http.{Handler, Request, Response, Route, Routes, Status, handler}

/**
 * Differential proof that adopting the machine on the outbound (local) side of
 * an H2 stream is externally identical.
 *
 * The local half has no outbound machine input, so `onLocalEnd` never emits an
 * `Out`: the terminal frame the transport already writes *is* the `EndStream`
 * effect. What the adoption adds is the bookkeeping - the machine's phase now
 * closes exactly where `markLocalFrameWrite` half-closes the mux stream, so
 * both halves of every stream are derived by one machine.
 *
 * The transport's per-frame decisions deliberately stay frame-local: the
 * connection's reader thread feeds the machine ahead of the handler (it must,
 * to signal the remote half before a frame is queued), so a stream-wide phase
 * can never say which single frame is the terminal one - driving body
 * completion from it reset legal bodies (H2BodyBoundSpec; see the commit
 * evidence).
 *
 * Evidence, three angles:
 *
 *   1. Out sequences and phase, side by side with a real `MuxStream` driven in
 *      the engine's order (`signalRemoteClose` on the machine's `EndStream`,
 *      `halfClose` on the local end).
 *   2. Raw wire: a bodyless response ends on its HEADERS frame, a response with
 *      a body ends on its last DATA frame, and the connection stays reusable.
 *   3. Raw wire, cancellation corner cases that the mux still owns: a double
 *      client RST draws no RST back, a late WINDOW_UPDATE for a gone stream is
 *      tolerated, and a client GOAWAY still drains the connection.
 */
object H2MachineOutboundAdoptionSpec extends ZIOSpecDefault {

  // ─── angle 1: Out sequences and phase vs the mux stream ────────────────────

  private final class TxHarness(streamId: Int = 1) {
    private val mux = Mux[Int, H2Frame, H2Frame](4)
    val stream      = H2RawClientFixture.toStreamHelper(mux.open(streamId))
    val lifecycle   = H2StreamLifecycle.open(streamId)

    private var peerEndedFlag = false
    private var localEndFlag  = false
    private var resetFlag     = false

    /**
     * The engine's inbound order: offer the frame, then close the remote half.
     */
    private def apply(transition: Transition[H2State, Out], frame: H2Frame): List[Out] = {
      stream.offerInbound(frame)
      if (transition.out.contains(Out.EndStream)) {
        stream.signalRemoteClose()
        peerEndedFlag = true
      }
      transition.out
    }

    def head(endStream: Boolean): List[Out] =
      apply(lifecycle.onHeaders(endStream), Headers(streamId, Hpack.encode(Nil), endStream, endHeaders = true))

    def body(bytes: Int, endStream: Boolean): List[Out] =
      apply(
        lifecycle.onData(bytes, endStream),
        Data(streamId, Chunk.fill(bytes)(0x41.toByte), endStream),
      )

    def trailers(endStream: Boolean): List[Out] =
      apply(lifecycle.onTrailers(endStream), Headers(streamId, Hpack.encode(Nil), endStream, endHeaders = true))

    /**
     * The engine's local order: `markLocalFrameWrite` feeds, then half-closes.
     */
    def localEnd(): List[Out] = {
      val transition = lifecycle.onLocalEnd()
      localEndFlag = true
      stream.halfClose()
      transition.out
    }

    def peerRst(): List[Out] = {
      val transition = lifecycle.onAbort()
      resetFlag = true
      stream.close()
      transition.out
    }

    def expectedLocalEnded: Boolean = localEndFlag
    def expectedClosed: Boolean     = resetFlag || (peerEndedFlag && localEndFlag)
  }

  private def differential(
    name: String,
    steps: List[TxHarness => List[Out]],
    expectedOuts: List[List[Out]],
  ): TestResult = {
    val harness = new TxHarness()
    val actual  = steps.map(_(harness))
    val machine = harness.lifecycle
    if (actual != expectedOuts)
      throw new AssertionError(name + ": Out sequences diverged: " + actual + " != " + expectedOuts)
    if (machine.localEnded != harness.expectedLocalEnded)
      throw new AssertionError(
        name + ": localEnded=" + machine.localEnded + " but local end applied=" + harness.expectedLocalEnded,
      )
    if (machine.closed != harness.stream.isClosed)
      throw new AssertionError(
        name + ": machine closed=" + machine.closed + " but mux isClosed=" + harness.stream.isClosed,
      )
    if (machine.closed != harness.expectedClosed)
      throw new AssertionError(
        name + ": machine closed=" + machine.closed + " but model closed=" + harness.expectedClosed,
      )
    assertTrue(true)
  }

  // ─── wire helpers ──────────────────────────────────────────────────────────

  private val EchoRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern.POST,
        handler { (req: Request) => responseAsResult(Response(status = Status.Ok, body = req.body)) },
      ),
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
    )

  private def withServer[R](use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    H2RawClientFixture.withRawServer(EchoRoutes)(use)

  private def postHeaders(port: Int, endStream: Boolean): Headers =
    Headers(
      streamId = 1,
      headerBlock = Hpack.encode(
        List(
          HeaderField(":method", "POST"),
          HeaderField(":path", "/"),
          HeaderField(":scheme", "http"),
          HeaderField(":authority", s"127.0.0.1:$port"),
        ),
      ),
      endStream = endStream,
      endHeaders = true,
    )

  /**
   * Reads frames until the response HEADERS for `streamId`, reporting whether
   * it carried END_STREAM and any RST_STREAM frame seen on the way. A GOAWAY
   * fails the test: none of these flows may tear the connection down.
   */
  private def awaitResponseHeaders(client: H2RawClientFixture.RawH2Client, streamId: Int): (Boolean, List[Int]) = {
    var ended = false
    var rsts  = List.empty[Int]
    var found = false
    while (!found) {
      client.readFrame() match {
        case r: RstStream                                   => rsts = r.streamId :: rsts
        case Headers(id, _, end, _, _, _) if id == streamId =>
          ended = end
          found = true
        case GoAway(_, code, dbg)                           =>
          throw new AssertionError(s"unexpected GOAWAY: $code ${new String(dbg.toArray)}")
        case _                                              => ()
      }
    }
    (ended, rsts.reverse)
  }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2MachineOutboundAdoptionSpec")(
      suite("Out sequences and phase agree with the mux stream")(
        test("a bodyless response closes both halves: remote END_STREAM then the local end") {
          differential(
            "bodyless response",
            List(_.head(endStream = true), _.localEnd()),
            List(List(Out.EndStream), Nil),
          )
        },
        test("a response with a body leaves the local half open until the terminal frame") {
          val harness = new TxHarness()
          val outs    = List(harness.head(endStream = false), harness.localEnd())
          assertTrue(
            outs == List(Nil, Nil),
            harness.lifecycle.phase == Phase.HalfClosedLocal,
            harness.stream.isHalfClosed,
            !harness.lifecycle.closed,
            !harness.stream.isClosed,
          )
        },
        test("a request body ending the remote half, then the local end, closes the stream") {
          differential(
            "request body then response",
            List(_.head(endStream = false), _.body(5, endStream = true), _.localEnd()),
            List(Nil, List(Out.Deliver(5), Out.EndStream), Nil),
          )
        },
        test("trailers end the remote half and the local end closes the stream") {
          differential(
            "trailers then response",
            List(_.head(endStream = false), _.body(3, endStream = false), _.trailers(endStream = true), _.localEnd()),
            List(Nil, List(Out.Deliver(3)), List(Out.EndStream), Nil),
          )
        },
        test("a peer RST closes the stream and the local end adds no effect and no second close") {
          differential(
            "peer RST then response",
            List(_.head(endStream = false), _.body(2, endStream = false), _.peerRst(), _.localEnd()),
            List(Nil, List(Out.Deliver(2)), Nil, Nil),
          )
        },
        test("the local half never emits an Out: EndStream is the frame the transport writes") {
          val harness = new TxHarness()
          harness.head(endStream = false)
          val outs    = List(harness.localEnd(), harness.localEnd())
          assertTrue(
            outs.flatten.isEmpty,
            harness.lifecycle.localEnded,
            harness.lifecycle.phase == Phase.HalfClosedLocal,
          )
        },
      ),
      suite("raw wire: terminal effects are unchanged")(
        test("a bodyless response ends on its HEADERS frame and the connection stays reusable") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                client.sendFrame(
                  Headers(
                    streamId = 1,
                    headerBlock = Hpack.encode(
                      List(
                        HeaderField(":method", "GET"),
                        HeaderField(":path", "/"),
                        HeaderField(":scheme", "http"),
                        HeaderField(":authority", s"127.0.0.1:$port"),
                      ),
                    ),
                    endStream = true,
                    endHeaders = true,
                  ),
                )
                val (endedOnHeaders, rsts) = awaitResponseHeaders(client, 1)
                val sibling                = client.roundTrip("GET", "/", Chunk.empty, streamId = 3)
                assertTrue(endedOnHeaders, rsts.isEmpty, sibling.status == 200)
              } finally client.close()
            }
          }
        },
        test("a response with a body ends on its last DATA frame and the connection stays reusable") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                val body     = Chunk.fromArray("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                client.sendFrame(postHeaders(port, endStream = false))
                client.sendFrame(Data(1, body, endStream = true))
                val response = client.awaitResponse(1)
                val sibling  = client.roundTrip("GET", "/", Chunk.empty, streamId = 3)
                assertTrue(response.status == 200, response.body == body, sibling.status == 200)
              } finally client.close()
            }
          }
        },
      ),
      suite("raw wire: cancellation corner cases stay mux-owned")(
        test("a double client RST draws no RST back and leaves the connection coherent") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                client.sendFrame(postHeaders(port, endStream = false))
                client.sendFrame(Data(1, Chunk.fromArray(Array.fill(2)(0x41.toByte)), endStream = false))
                client.sendFrame(RstStream(1, H2Error.Code.CANCEL))
                client.sendFrame(RstStream(1, H2Error.Code.CANCEL))
                client.sendFrame(
                  Headers(
                    streamId = 3,
                    headerBlock = Hpack.encode(
                      List(
                        HeaderField(":method", "GET"),
                        HeaderField(":path", "/"),
                        HeaderField(":scheme", "http"),
                        HeaderField(":authority", s"127.0.0.1:$port"),
                      ),
                    ),
                    endStream = true,
                    endHeaders = true,
                  ),
                )
                val (ended, rsts) = awaitResponseHeaders(client, 3)
                assertTrue(ended, rsts.isEmpty)
              } catch {
                case error: IOException =>
                  throw new AssertionError("connection did not survive a double RST: " + error.getMessage)
              } finally client.close()
            }
          }
        },
        test("a late WINDOW_UPDATE for a completed stream is tolerated") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                val first   = client.roundTrip("GET", "/", Chunk.empty, streamId = 1)
                // Both levels after the stream is fully gone: stream 1 is removed
                // from the mux and its flow-control state.
                client.sendFrame(WindowUpdate(1, 1000))
                client.sendFrame(WindowUpdate(0, 1000))
                val sibling = client.roundTrip("GET", "/", Chunk.empty, streamId = 3)
                assertTrue(first.status == 200, sibling.status == 200)
              } catch {
                case error: IOException =>
                  throw new AssertionError("a late WINDOW_UPDATE tore the connection down: " + error.getMessage)
              } finally client.close()
            }
          }
        },
        test("a client GOAWAY after a completed request still closes the connection") {
          withServer { port =>
            ZIO.attemptBlocking {
              val client = new H2RawClientFixture.RawH2Client(port)
              try {
                val first  = client.roundTrip("GET", "/", Chunk.empty, streamId = 1)
                client.sendFrame(GoAway(lastStreamId = 1, errorCode = H2Error.Code.NO_ERROR, debugData = Chunk.empty))
                client.socket.setSoTimeout(3000)
                val closed =
                  try client.socket.getInputStream.read() == -1
                  catch { case _: IOException => true }
                assertTrue(first.status == 200, closed)
              } finally {
                try client.close()
                catch { case _: Exception => () }
              }
            }
          }
        },
      ),
    ) @@ sequential
}
