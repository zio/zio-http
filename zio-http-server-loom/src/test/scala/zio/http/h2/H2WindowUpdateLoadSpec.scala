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
 * Reproducible load evidence for the WINDOW_UPDATE credit policy.
 *
 * `h2load`, `wrk` and `nghttp` are not installed in this environment, so the
 * raw window-honouring client (`SlicedH2Client`) is the evidence of record: it
 * advertises the same SETTINGS as a real peer, never exceeds either window, and
 * only makes progress when the server actually credits. The numbers these cells
 * print are transcribed into `docs/plans/load-evidence.md`.
 *
 * They are assertions rather than a print-only benchmark so a regression in
 * credit accounting (a missing WINDOW_UPDATE, a doubled charge, a stalled
 * connection window) fails the suite instead of only skewing a report.
 */
object H2WindowUpdateLoadSpec extends ZIOSpecDefault {

  private val MiB = 1024 * 1024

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
    suite("H2WindowUpdateLoadSpec")(
      test("a 1 MiB single-stream upload completes with half-window credit") {
        withServer(CountRoutes) { port =>
          ZIO.attemptBlocking {
            val body   = Array.fill[Byte](MiB)(0x41.toByte)
            val client = new SlicedH2Client(port, sliceBytes = 16384)
            try {
              val started   = java.lang.System.nanoTime()
              val outcome   = client.upload("/count", body, streamId = 1)
              val elapsed   = (java.lang.System.nanoTime() - started) / 1000000L
              val streamWus = client.windowUpdatesFor(1)
              val wuBytes   = streamWus.foldLeft(0L)(_ + _.toLong)
              println(
                s"[H2WindowUpdateLoadSpec] single bodyBytes=${body.length} dataFrames=${client.dataFramesSent} " +
                  s"streamWus=${streamWus.length} streamWuBytes=$wuBytes " +
                  s"connectionWus=${client.windowUpdatesFor(0).length} elapsedMs=$elapsed",
              )
              val expected  = math.ceil(body.length.toDouble / FlowController.StreamCreditThreshold.toDouble).toInt
              assertTrue(
                outcome.completed,
                outcome.status == 200,
                outcome.bodyText == body.length.toString,
                client.resets.isEmpty,
                client.goAway.isEmpty,
                streamWus.nonEmpty,
                // Half-window amortisation, with one increment of slack for the
                // terminal frame whose credit moves to the connection pool.
                streamWus.length <= expected,
                streamWus.forall(_ >= FlowController.StreamCreditThreshold.toInt),
                wuBytes <= body.length.toLong,
              )
            } finally client.close()
          }
        }
      },
      test("eight concurrent 1 MiB streams complete on one connection") {
        withServer(CountRoutes) { port =>
          ZIO.attemptBlocking {
            val streams = List(1, 3, 5, 7, 9, 11, 13, 15)
            val body    = Array.fill[Byte](MiB)(0x42.toByte)
            val client  = new SlicedH2Client(port, sliceBytes = 16384)
            try {
              val started      = java.lang.System.nanoTime()
              val outcomes     = client.uploadMany("/count", body, streams)
              val elapsed      = (java.lang.System.nanoTime() - started) / 1000000L
              val perStreamWus = streams.map(id => id -> client.windowUpdatesFor(id))
              println(
                s"[H2WindowUpdateLoadSpec] concurrent streams=${streams.length} bodyBytesEach=${body.length} " +
                  s"totalBytes=${body.length.toLong * streams.length} dataFrames=${client.dataFramesSent} " +
                  s"streamWus=${perStreamWus.map(_._2.length)} streamWuBytes=" +
                  s"${perStreamWus.map(pair => pair._2.foldLeft(0L)(_ + _.toLong))} " +
                  s"connectionWus=${client.windowUpdatesFor(0).length} elapsedMs=$elapsed",
              )
              assertTrue(
                streams.forall(id => outcomes.get(id).exists(o => o.completed && o.status == 200)),
                streams.forall(id => outcomes.get(id).exists(_.bodyText == body.length.toString)),
                client.resets.isEmpty,
                client.goAway.isEmpty,
                perStreamWus.forall(_._2.nonEmpty),
                // Credit stays per stream: no stream may be credited far beyond
                // the bytes it actually sent.
                perStreamWus.forall(pair => pair._2.foldLeft(0L)(_ + _.toLong) <= body.length.toLong),
              )
            } finally client.close()
          }
        }
      } @@ TestAspect.ifEnvSet("H2_LOAD_FULL"),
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
