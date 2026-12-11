package zio.http.h2

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
  DefectHandler,
  Method,
  Request,
  Response,
  Route,
  Routes,
  ServerHandle,
  Status,
  handler,
}
import zio.http.ResultType._

/**
 * WINDOW_UPDATE flood bound (RFC 9113 section 6.9.1).
 *
 * Credit is granted at a byte threshold - half a window - but the mux's inbound
 * queue is bounded by *frame count*. A peer is free to spend a 64 KiB window on
 * 65536 one-byte DATA frames, so two things have to hold:
 *
 *   1. the credit site must not answer one frame with one frame: WINDOW_UPDATE
 *      traffic must amortise at half-window batches, not per DATA frame;
 *   2. the connection must not die or grow without bound when the peer's
 *      frame-per-byte ratio is hostile: the reader applies bounded backpressure
 *      to a full stream queue instead of failing the connection.
 *
 * These cells pin both from the wire, and pin that a per-stream WINDOW_UPDATE
 * is never emitted after the peer's END_STREAM.
 */
object H2WindowUpdateFloodBoundSpec extends ZIOSpecDefault {

  private val CountRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/count"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2WindowUpdateFloodBoundSpec")(
      test("a 1-byte DATA trickle of 256 KiB completes and WINDOW_UPDATEs amortise at half-window batches") {
        withServer(CountRoutes) { port =>
          ZIO.attemptBlocking {
            val body   = Array.fill[Byte](256 * 1024)(0x41.toByte)
            val client = new SlicedH2Client(port, sliceBytes = 1)
            try {
              val started   = java.lang.System.nanoTime()
              val outcome   = client.upload("/count", body, streamId = 1)
              val elapsed   = (java.lang.System.nanoTime() - started) / 1000000L
              val streamWus = client.windowUpdatesFor(1)
              val connWus   = client.windowUpdatesFor(0)
              val wuBytes   = streamWus.foldLeft(0L)(_ + _.toLong)
              println(
                s"[H2WindowUpdateFloodBoundSpec] trickle dataFrames=${client.dataFramesSent} bodyBytes=${body.length} " +
                  s"streamWus=${streamWus.length} streamWuBytes=$wuBytes connectionWus=${connWus.length} " +
                  s"elapsedMs=$elapsed",
              )

              assertTrue(
                outcome.completed,
                outcome.status == 200,
                outcome.bodyText == body.length.toString,
                client.resets.isEmpty,
                client.goAway.isEmpty,
                // One DATA frame per body byte: the fragmentation the bound is
                // about. A deadlock or a short read shows up in these two.
                client.dataFramesSent == body.length,
                streamWus.nonEmpty,
                // Amortised bound: every increment at least half a window, and
                // the sum never exceeds the bytes actually received.
                streamWus.forall(_ >= FlowController.StreamCreditThreshold.toInt),
                wuBytes <= body.length.toLong,
                // At most one WINDOW_UPDATE per half-window batch of bytes,
                // i.e. one per 32768 DATA frames here - not one per frame.
                streamWus.length.toLong * FlowController.StreamCreditThreshold <= body.length.toLong,
                streamWus.length * 1000 < client.dataFramesSent,
              )
            } finally client.close()
          }
        }
      },
      test("no per-stream WINDOW_UPDATE is written after the peer's END_STREAM") {
        withServer(CountRoutes) { port =>
          ZIO.attemptBlocking {
            val body   = Array.fill[Byte](96 * 1024)(0x42.toByte)
            val client = new SlicedH2Client(port, sliceBytes = 3)
            try {
              val outcome       = client.upload("/count", body, streamId = 1)
              val ordered       = client.events
              // The response HEADERS follow the request-side body loop, so every
              // per-stream credit frame the server owed for this request was
              // written before that position. A stream WINDOW_UPDATE after it
              // would be credit for a half-closed(remote) stream.
              val responseIndex = ordered.indexWhere {
                case SlicedH2Client.ResponseHeaders(1) => true
                case _                                 => false
              }
              val lateStreamWus = ordered.zipWithIndex.collect {
                case (SlicedH2Client.WindowUpdateFrame(1, _), index) if index > responseIndex => index
              }
              println(
                s"[H2WindowUpdateFloodBoundSpec] endStream dataFrames=${client.dataFramesSent} " +
                  s"streamWus=${client.windowUpdatesFor(1).length} responseIndex=$responseIndex " +
                  s"lateStreamWus=${lateStreamWus.length}",
              )
              assertTrue(
                outcome.completed,
                outcome.status == 200,
                outcome.bodyText == body.length.toString,
                responseIndex >= 0,
                client.windowUpdatesFor(1).nonEmpty,
                lateStreamWus.isEmpty,
              )
            } finally client.close()
          }
        }
      },
      test("the per-stream credit threshold never exceeds the advertised window") {
        // A fixed half-of-64-KiB threshold would never be reached when
        // `initialWindowSize` is configured below it: the receiver would hold a
        // permanently zero window instead of crediting it back.
        val small          = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 16384)
        small.registerStream(1)
        small.onDataReceived(1, 16384)
        small.onDataDequeued(1, 16384)
        val smallIncrement = small.takeStreamCredit(1)
        small.onCreditEmitted(1, smallIncrement)

        // The documented default is unchanged: half of the 65535 window.
        val standard        = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        standard.registerStream(1)
        standard.onDataReceived(1, FlowController.StreamCreditThreshold.toInt - 1)
        standard.onDataDequeued(1, FlowController.StreamCreditThreshold.toInt - 1)
        val beforeThreshold = standard.takeStreamCredit(1)
        standard.onDataReceived(1, 1)
        standard.onDataDequeued(1, 1)
        val atThreshold     = standard.takeStreamCredit(1)
        standard.onCreditEmitted(1, atThreshold)

        println(
          s"[H2WindowUpdateFloodBoundSpec] threshold smallIncrement=$smallIncrement " +
            s"beforeThreshold=$beforeThreshold atThreshold=$atThreshold " +
            s"smallRestored=${small.streamReceiveWindow(1)} restored=${standard.streamReceiveWindow(1)}",
        )

        assertTrue(
          smallIncrement == 16384,
          small.streamReceiveWindow(1) == 16384,
          beforeThreshold == 0,
          atThreshold == FlowController.StreamCreditThreshold.toInt,
          standard.streamReceiveWindow(1) == 65535,
        )
      },
    ) @@ sequential

  private def withServer(routes: Routes[Any])(
    use: Int => ZIO[Any, Throwable, TestResult],
  ): ZIO[Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          ServerHandle.live(
            List(
              new H2Transport(routes, Context.empty, Connector(bind = BindAddress.localhost(0)), DefectHandler.default)
                .start(),
            ),
          ),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, p) => p
          case other                  => throw new AssertionError("Expected a TCP binding: " + other)
        }
        use(port)
      }
}
