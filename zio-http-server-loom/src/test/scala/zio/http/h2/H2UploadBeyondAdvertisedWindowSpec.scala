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
 * The production bug, end to end: a 1 MiB single-stream request upload against
 * a window-honoring peer.
 *
 * Before receive flow control existed the server advertised 65535 and never
 * emitted WINDOW_UPDATE, so a compliant peer stalled as soon as 64 KiB of body
 * were outstanding. This cell is the headline evidence (h2load/wrk are not
 * installed in this environment): the upload completes, every byte is received,
 * the credit that made it possible is bounded by what was consumed, and no
 * WINDOW_UPDATE is spent after the stream ended.
 */
object H2UploadBeyondAdvertisedWindowSpec extends ZIOSpecDefault {

  private val Mebibyte = 1024 * 1024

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
    suite("H2UploadBeyondAdvertisedWindowSpec")(
      test("a 1 MiB upload completes against a peer that honours the advertised windows") {
        withServer { port =>
          ZIO.attemptBlocking {
            val body   = Chunk.fromArray(Array.fill(Mebibyte)(0x61.toByte))
            val client = new H2RawWindowClient(port)
            try {
              val startedAt         = java.lang.System.nanoTime()
              val outcome           = client.upload("/count", body, streamId = 1)
              val elapsedMs         = (java.lang.System.nanoTime() - startedAt) / 1000000L
              val streamWus         = client.windowUpdatesFor(1)
              val streamWuBytes     = client.windowUpdateBytesFor(1)
              val connectionWus     = client.windowUpdatesFor(0)
              val connectionWuBytes = client.windowUpdateBytesFor(0)
              // Nothing may arrive after the stream ended.
              val streamWusAtEnd    = streamWus.length
              client.readUntilQuiet(300)
              val streamWusAfterEnd = client.windowUpdatesFor(1).length
              println(
                s"[H2UploadBeyondAdvertisedWindowSpec] bytes=${body.length} status=${outcome.status} " +
                  s"completed=${outcome.completed} elapsedMs=$elapsedMs dataFrames=${client.dataFramesSent} " +
                  s"streamWuCount=$streamWusAtEnd streamWuBytes=$streamWuBytes " +
                  s"connectionWuCount=${connectionWus.length} connectionWuBytes=$connectionWuBytes " +
                  s"streamWusAfterEnd=$streamWusAfterEnd",
              )
              assertTrue(
                outcome.completed,
                outcome.status == 200,
                outcome.bodyText == Mebibyte.toString,
                // Credit is bounded by what the peer actually sent, and is
                // amortised at half-window thresholds rather than per frame.
                streamWuBytes <= body.length.toLong,
                connectionWuBytes <= body.length.toLong,
                streamWusAtEnd <= math.ceil(Mebibyte.toDouble / FlowController.StreamCreditThreshold.toDouble).toInt,
                streamWusAfterEnd == streamWusAtEnd,
                client.resets.isEmpty,
                client.goAway.isEmpty,
              )
            } finally client.close()
          }
        }
      },
      test("the same connection serves a second 1 MiB upload on a later stream") {
        withServer { port =>
          ZIO.attemptBlocking {
            val body   = Chunk.fromArray(Array.fill(Mebibyte)(0x62.toByte))
            val client = new H2RawWindowClient(port)
            try {
              val first  = client.upload("/count", body, streamId = 1)
              val second = client.upload("/count", body, streamId = 3)
              assertTrue(
                first.completed,
                first.status == 200,
                first.bodyText == Mebibyte.toString,
                second.completed,
                second.status == 200,
                second.bodyText == Mebibyte.toString,
                client.windowUpdateBytesFor(3) <= body.length.toLong,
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
