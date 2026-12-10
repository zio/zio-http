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
 * A frame that arrives after the peer's END_STREAM closes only its own stream.
 *
 * Before the hardening fix the frame reached `deliverOpenedFrame` while the mux
 * stream was half-closed(remote) - not `isClosed` - so the machine failed it
 * with `STREAM_CLOSED`, the discarded `Out.ResetStream` left the mux entry
 * untouched, and `offerInbound` surfaced a mux error that cancelled every
 * sibling. These cells pin the stream-local outcome on the wire: exactly one
 * RST_STREAM for the offending stream, no GOAWAY, and a sibling served normally
 * on the same connection.
 */
object H2InboundFrameAfterEndSpec extends ZIOSpecDefault {

  private val SlowRoutes: Routes[Any] =
    Routes(
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
      Route(
        RoutePattern(Method.POST, "/slow"),
        handler { (request: Request) =>
          // Keep the stream half-closed(remote) long enough for the extra frame
          // to reach the reader while the mux entry still exists.
          Thread.sleep(400L)
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
    )

  private def bytes(count: Int): Chunk[Byte] = Chunk.fromArray(Array.fill(count)(0x41.toByte))

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2InboundFrameAfterEndSpec")(
      test("DATA after DATA(END_STREAM) resets only its stream, no GOAWAY, sibling served") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new H2RawWindowClient(port)
            try {
              client.sendUncheckedHeaders("POST", "/slow", streamId = 1, endStream = false)
              client.sendUnchecked(Data(streamId = 1, data = bytes(8), endStream = true))
              // The illegal frame: a DATA payload after the peer's END_STREAM.
              client.sendUnchecked(Data(streamId = 1, data = bytes(4), endStream = false))
              client.readUntilQuiet(600)

              val reset   = client.resetFor(1)
              val goAway  = client.goAway
              val sibling =
                try {
                  val outcome = client.get("/", streamId = 3)
                  outcome.completed && outcome.status == 200
                } catch { case _: java.io.IOException => false }

              assertTrue(
                reset.contains(H2Error.Code.STREAM_CLOSED),
                goAway.isEmpty,
                sibling,
              )
            } finally client.close()
          }
        }
      },
      test("HEADERS after END_STREAM resets only its stream, no GOAWAY, sibling served") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new H2RawWindowClient(port)
            try {
              client.sendUncheckedHeaders("POST", "/slow", streamId = 1, endStream = false)
              client.sendUnchecked(Data(streamId = 1, data = bytes(8), endStream = true))
              // A second HEADERS block on a half-closed(remote) stream: the
              // machine classifies it as trailers and, because the peer's half
              // is already closed, answers with the RFC 9113 5.1 stream error
              // STREAM_CLOSED (H2StreamMachine.onTrailers) - the same code DATA
              // after END_STREAM gets.
              client.sendUncheckedHeaders("POST", "/slow", streamId = 1, endStream = true)
              client.readUntilQuiet(600)

              val reset   = client.resetFor(1)
              val goAway  = client.goAway
              val sibling =
                try {
                  val outcome = client.get("/", streamId = 3)
                  outcome.completed && outcome.status == 200
                } catch { case _: java.io.IOException => false }

              println(s"[H2InboundFrameAfterEndSpec] headers-after-end reset=$reset goAway=$goAway sibling=$sibling")
              assertTrue(
                reset.contains(H2Error.Code.STREAM_CLOSED),
                goAway.isEmpty,
                sibling,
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
                SlowRoutes,
                Context.empty,
                Connector(bind = BindAddress.localhost(0)),
                DefectHandler.default,
              ).start(),
            ),
          ),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, p) => p
          case other                  => throw new AssertionError("Expected TCP binding but found: " + other)
        }
        use(port)
      }
}
