package zio.http.h2

import java.io.{EOFException, IOException}
import java.time.Duration
import java.util.concurrent.{CountDownLatch, TimeUnit}

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, Hpack}
import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
  Handler,
  LoomServer,
  Method,
  Protocol,
  Request,
  Response,
  Route,
  Routes,
  ServerHandle,
  Status,
  handler,
}

/**
 * Graceful H2 drain against a real LoomServer on loopback:
 *   - an in-flight stream finishes after GOAWAY(NO_ERROR) with the real
 *     lastStreamId (never Int.MaxValue);
 *   - a new stream opened after GOAWAY is refused with REFUSED_STREAM;
 *   - an idle connection drains and closes promptly;
 *   - a bounded shutdown timeout force-closes a stuck connection without
 *     hanging readers/writers.
 *
 * The existing `IdleTimeoutGoAwaySpec` continues to pin the idle-timeout GOAWAY
 * path.
 */
object H2DrainIntegrationSpec extends ZIOSpecDefault {

  private val OkRoutes: Routes[Any] = Routes(
    Route(RoutePattern.GET, Handler.succeed(Response.text("ok"))),
  )

  private final class DrainH2Client(port: Int) extends H2RawClientFixture.RawWireH2Client(port, 20000) {
    handshake()

    def sendGet(path: String, streamId: Int): Unit =
      sendFrame(
        Headers(
          streamId = streamId,
          headerBlock = Hpack.encode(
            List(
              HeaderField(":method", "GET"),
              HeaderField(":path", path),
              HeaderField(":scheme", "http"),
              HeaderField(":authority", s"127.0.0.1:$port"),
            ),
          ),
          endStream = true,
          endHeaders = true,
        ),
      )

    def readUntilGoAway(): GoAway = {
      var result: GoAway = null
      while (result == null) {
        readFrame() match {
          case g: GoAway       => result = g
          case s: Settings     => if (!s.ack) sendFrame(Settings(ack = true, Nil))
          case _: WindowUpdate => ()
          case _               => ()
        }
      }
      result
    }

    def awaitClosed(): Boolean =
      try {
        while (true) readFrame()
        false
      } catch {
        case _: EOFException             => true
        case _: IOException              => true
        case _: java.net.SocketException => true
      }
  }

  private def startServer(routes: Routes[Any], connector: Connector): (Int, ServerHandle) = {
    val handle = LoomServer(connector).serve(routes, Context.empty)
    val port   = handle.bindings.head.address match {
      case BoundAddress.Tcp(_, p) => p
      case other                  => throw new AssertionError("Expected TCP binding but found: " + other)
    }
    (port, handle)
  }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2DrainIntegrationSpec")(
      test("in-flight stream finishes after GOAWAY with real lastStreamId; new stream is refused") {
        ZIO.attemptBlocking {
          val started        = new CountDownLatch(1)
          val release        = new CountDownLatch(1)
          val slowRoute      = Route(
            RoutePattern(Method.GET, "/slow"),
            handler { (_: Request) =>
              started.countDown()
              release.await(10, TimeUnit.SECONDS)
              responseAsResult(Response(status = Status.Ok, body = Body.fromString("finished")))
            },
          )
          val (port, handle) =
            startServer(Routes(slowRoute), Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2C()))
          val client         = new DrainH2Client(port)
          try {
            client.sendGet("/slow", 1)
            val inHandler = started.await(5, TimeUnit.SECONDS)
            handle.shutdown(Duration.ofSeconds(10))
            val goAway    = client.readUntilGoAway()
            val goAwayOk  =
              goAway != null && goAway.errorCode == H2Error.Code.NO_ERROR && goAway.lastStreamId == 1

            client.sendGet("/slow", 3)

            // The in-flight stream 1 keeps the connection open; the server
            // must refuse the post-GOAWAY stream 3 before the handler releases.
            var refused = false
            while (!refused) {
              client.readFrame() match {
                case RstStream(3, code) =>
                  if (code == H2Error.Code.REFUSED_STREAM) refused = true
                case s: Settings        =>
                  if (!s.ack) client.sendFrame(Settings(ack = true, Nil))
                case _                  => ()
              }
            }
            release.countDown()

            var status     = -1
            var body       = ""
            var done       = false
            while (!done) {
              client.readFrame() match {
                case Headers(1, block, endStream, _, _, _)   =>
                  Hpack.decode(block) match {
                    case Right(fields) =>
                      status = fields.find(_.name == ":status").map(_.value.toInt).getOrElse(-1)
                      if (endStream) done = true
                    case Left(error)   => throw new AssertionError("HPACK decode failed: " + error)
                  }
                case Data(1, data, endStream, _)             =>
                  body = body + new String(data.toArray, java.nio.charset.StandardCharsets.UTF_8)
                  if (endStream) done = true
                case s: Settings                             =>
                  if (!s.ack) client.sendFrame(Settings(ack = true, Nil))
                case _: WindowUpdate | _: Ping | _: Priority => ()
                case _                                       => ()
              }
            }
            val closed     = client.awaitClosed()
            val terminated = handle.awaitShutdown(Duration.ofSeconds(5))
            assertTrue(
              inHandler,
              goAwayOk,
              refused,
              status == 200,
              body == "finished",
              done,
              closed,
              terminated,
            )
          } finally {
            release.countDown()
            client.close()
            handle.shutdownNowAndWait()
          }
        }
      },
      test("idle H2 connection receives GOAWAY and closes promptly on graceful shutdown") {
        ZIO.attemptBlocking {
          val (port, handle) =
            startServer(OkRoutes, Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2C()))
          val client         = new DrainH2Client(port)
          try {
            val begin      = java.lang.System.nanoTime()
            handle.shutdown(Duration.ofSeconds(5))
            val goAway     = client.readUntilGoAway()
            val closed     = client.awaitClosed()
            val terminated = handle.awaitShutdown(Duration.ofSeconds(2))
            val elapsedMs  = (java.lang.System.nanoTime() - begin) / 1000000L
            assertTrue(
              goAway.errorCode == H2Error.Code.NO_ERROR,
              goAway.lastStreamId == 0,
              closed,
              terminated,
              elapsedMs < 2000L,
            )
          } finally {
            client.close()
            handle.shutdownNowAndWait()
          }
        }
      },
      test("bounded shutdown timeout force-closes a stuck H2 connection") {
        ZIO.attemptBlocking {
          val started        = new CountDownLatch(1)
          val release        = new CountDownLatch(1)
          val stuck          = Route(
            RoutePattern(Method.GET, "/stuck"),
            handler { (_: Request) =>
              started.countDown()
              release.await(30, TimeUnit.SECONDS)
              responseAsResult(Response.ok)
            },
          )
          val (port, handle) =
            startServer(Routes(stuck), Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2C()))
          val client         = new DrainH2Client(port)
          try {
            client.sendGet("/stuck", 1)
            val inHandler  = started.await(5, TimeUnit.SECONDS)
            val begin      = java.lang.System.nanoTime()
            handle.shutdown(Duration.ofMillis(200))
            val terminated = handle.awaitShutdown(Duration.ofSeconds(5))
            val elapsedMs  = (java.lang.System.nanoTime() - begin) / 1000000L
            val closed     = client.awaitClosed()
            assertTrue(inHandler, terminated, elapsedMs < 5000L, closed)
          } finally {
            release.countDown()
            client.close()
            handle.shutdownNowAndWait()
          }
        }
      },
    ) @@ sequential
}
