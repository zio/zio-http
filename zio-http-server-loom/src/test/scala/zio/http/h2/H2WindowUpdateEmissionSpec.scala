package zio.http.h2

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h2.H2Frame._
import zio.http.ResultType._
import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
  DefectHandler,
  Handler,
  Method,
  Request,
  Response,
  Route,
  Routes,
  ServerHandle,
  Status,
  handler,
}

/**
 * WINDOW_UPDATE emission (RFC 9113 section 6.9.1).
 *
 * The enforced receive windows from `H2ReceiveWindowAccountingSpec` are only
 * half of the fix: without credit on the wire, a compliant peer still stalls
 * once the advertised window is spent. These cells pin the emission side:
 * credit arrives at half-window thresholds under the connection write lock, an
 * upload beyond the 64 KiB stream window completes, the connection window is
 * announced once at setup, and no per-stream WINDOW_UPDATE follows a stream's
 * END_STREAM.
 */
object H2WindowUpdateEmissionSpec extends ZIOSpecDefault {

  private val CountRoutes: Routes[Any] =
    Routes(
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
      Route(
        RoutePattern(Method.POST, "/count"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2WindowUpdateEmissionSpec")(
      test("an upload beyond the stream window completes and is credited at half-window thresholds") {
        withServer { port =>
          ZIO.attemptBlocking {
            val body   = Chunk.fromArray(Array.fill(102400)(0x41.toByte))
            val client = new H2RawWindowClient(port)
            try {
              val outcome     = client.upload("/count", body, streamId = 1)
              val streamSizes = client.windowUpdatesFor(1)
              val expected    = math.ceil(body.length.toDouble / FlowController.StreamCreditThreshold.toDouble).toInt
              println(
                s"[H2WindowUpdateEmissionSpec] body=${body.length} streamWus=$streamSizes " +
                  s"streamWuBytes=${client.windowUpdateBytesFor(1)} connectionWus=${client.windowUpdatesFor(0)}",
              )
              assertTrue(
                outcome.completed,
                outcome.status == 200,
                outcome.bodyText == body.length.toString,
                streamSizes.nonEmpty,
                // ceil(100 KiB / 32 KiB) = 4; never one WU per DATA frame.
                streamSizes.length <= expected + 1,
                client.windowUpdateBytesFor(1) <= body.length.toLong,
                client.resets.isEmpty,
                client.goAway.isEmpty,
              )
            } finally client.close()
          }
        }
      },
      test("no per-stream WINDOW_UPDATE follows the stream's END_STREAM") {
        withServer { port =>
          ZIO.attemptBlocking {
            // Deliberately not a multiple of the credit threshold: the leftover
            // bytes must be returned at the connection level, not as a
            // stream-level WINDOW_UPDATE after the peer finished.
            val body   = Chunk.fromArray(Array.fill(100000)(0x42.toByte))
            val client = new H2RawWindowClient(port)
            try {
              val outcome     = client.upload("/count", body, streamId = 1)
              val whileOpen   = client.windowUpdatesFor(1).length
              client.readUntilQuiet(300)
              val afterStream = client.windowUpdatesFor(1).length
              println(
                s"[H2WindowUpdateEmissionSpec] endStream body=${body.length} wusDuringUpload=$whileOpen " +
                  s"wusAfterEndStream=${afterStream - whileOpen} connectionWus=${client.windowUpdatesFor(0)}",
              )
              assertTrue(
                outcome.completed,
                outcome.status == 200,
                afterStream == whileOpen,
              )
            } finally client.close()
          }
        }
      },
      test("no connection-level WINDOW_UPDATE is written before a body is read") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new H2RawWindowClient(port)
            try {
              client.readUntilQuiet(100)
              val connectionGrowth = client.windowUpdatesFor(0)
              println(s"[H2WindowUpdateEmissionSpec] connectionWindowUpdatesAtSetup=$connectionGrowth")
              assertTrue(
                connectionGrowth.isEmpty,
                // The peer's connection window is the RFC default until real
                // consumption earns credit.
                client.advertisedInitialWindowSize == H2Settings.DefaultInitialWindowSize,
              )
            } finally client.close()
          }
        }
      },
      test("two concurrent uploads are each credited only for their own stream") {
        withServer { port =>
          ZIO.attemptBlocking {
            val half   = Chunk.fromArray(Array.fill(16384)(0x43.toByte))
            val client = new H2RawWindowClient(port)
            try {
              client.sendUncheckedHeaders("POST", "/count", streamId = 1, endStream = false)
              client.sendUncheckedHeaders("POST", "/count", streamId = 3, endStream = false)
              // 32768 bytes per stream in two frames: each stream stays inside
              // its 64 KiB window, so no stream-level WINDOW_UPDATE is owed and
              // one stream's bytes must never be charged to the other.
              client.sendUnchecked(Data(streamId = 1, data = half, endStream = false))
              client.sendUnchecked(Data(streamId = 3, data = half, endStream = false))
              client.sendUnchecked(Data(streamId = 1, data = half, endStream = true))
              client.sendUnchecked(Data(streamId = 3, data = half, endStream = true))
              val first  = client.awaitResponse(1)
              val second = client.awaitResponse(3)
              client.readUntilQuiet(200)
              assertTrue(
                first.completed,
                first.status == 200,
                first.bodyText == "32768",
                second.completed,
                second.status == 200,
                second.bodyText == "32768",
                client.windowUpdatesFor(1).isEmpty,
                client.windowUpdatesFor(3).isEmpty,
                client.resets.isEmpty,
                client.goAway.isEmpty,
              )
            } finally client.close()
          }
        }
      },
    ) @@ sequential

  private def withServer[R](use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          ServerHandle.live(
            List(
              new H2Transport(
                CountRoutes,
                Context.empty,
                Connector(bind = BindAddress.localhost(0)),
                DefectHandler.default,
              )
                .start(),
            ),
          ),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, value) => value
          case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
        }
        use(port)
      }
}
