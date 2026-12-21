package zio.http

import java.io.{EOFException, IOException}
import java.net.{ConnectException, InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{CountDownLatch, TimeUnit}

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h1.H1RawClientFixture.RawH1Client
import zio.http.h2.H2RawClientFixture.RawWireH2Client
import zio.http.h2.H2Frame.{Data, GoAway, Headers, Ping, Priority, RstStream, Settings, WindowUpdate}
import zio.http.h2.hpack.{HeaderField, Hpack}
import zio.http.h2.H2RawClientFixture

/**
 * Server lifecycle hardening: multi-connector coordinated drain, transactional
 * bind rollback, bind-conflict pre-check, concurrent/idempotent shutdown,
 * immediate force-close, and shutdown-timeout validation.
 */
object ServerLifecycleIntegrationSpec extends ZIOSpecDefault {

  private final class SimpleH2Client(port: Int) extends RawWireH2Client(port, 20000) {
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

    def awaitResponse(streamId: Int): (Int, String) = {
      var status = -1
      val body   = new java.io.ByteArrayOutputStream()
      var done   = false
      while (!done) {
        readFrame() match {
          case Headers(sid, block, endStream, _, _, _) if sid == streamId         =>
            Hpack.decode(block) match {
              case Right(fields) =>
                status = fields.find(_.name == ":status").map(_.value.toInt).getOrElse(-1)
                if (endStream) done = true
              case Left(error)   => throw new AssertionError("HPACK decode failed: " + error)
            }
          case Data(sid, data, endStream, _) if sid == streamId                   =>
            body.write(data.toArray)
            if (endStream) done = true
          case s: Settings                                                        =>
            if (!s.ack) sendFrame(Settings(ack = true, Nil))
          case _: WindowUpdate | _: Ping | _: Priority | _: GoAway | _: RstStream => ()
          case _                                                                  => ()
        }
      }
      (status, new String(body.toByteArray, StandardCharsets.UTF_8))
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

  private def freePort(): Int = {
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()
  }

  private def portIsFree(port: Int): Boolean =
    try {
      val socket = new ServerSocket()
      try {
        socket.bind(new InetSocketAddress("127.0.0.1", port))
        true
      } finally socket.close()
    } catch {
      case _: IOException => false
    }

  private def connectionRefused(port: Int): Boolean =
    try {
      val socket = new Socket()
      try {
        socket.connect(new InetSocketAddress("127.0.0.1", port), 500)
        false
      } finally socket.close()
    } catch {
      case _: ConnectException => true
    }

  private def tcpPort(handle: ServerHandle, protocol: Protocol): Int =
    handle.bindings.collectFirst {
      case BoundConnector(BoundAddress.Tcp(_, port), p) if p == protocol => port
    }
      .getOrElse(throw new AssertionError("Missing binding for " + protocol + ": " + handle.bindings))

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("ServerLifecycleIntegrationSpec")(
      test("multi-connector H1C+H2C drains both bindings together") {
        ZIO.attemptBlocking {
          val started   = new CountDownLatch(2)
          val release   = new CountDownLatch(1)
          val slowRoute = Route(
            RoutePattern(Method.GET, "/slow"),
            handler { (_: Request) =>
              started.countDown()
              release.await(10, TimeUnit.SECONDS)
              responseAsResult(Response(status = Status.Ok, body = Body.fromString("multi-ok")))
            },
          )
          val h1Conn    = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C())
          val h2Conn    = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2C())
          val handle    = LoomServer(h1Conn, h2Conn).serve(Routes(slowRoute), Context.empty)
          val h1Port    = tcpPort(handle, Protocol.H1C())
          val h2Port    = tcpPort(handle, Protocol.H2C())
          val h1        = new RawH1Client(h1Port)
          val h2        = new SimpleH2Client(h2Port)
          try {
            h1.sendRaw("GET /slow HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            h2.sendGet("/slow", 1)
            val bothStarted        = started.await(5, TimeUnit.SECONDS)
            handle.shutdown(Duration.ofSeconds(10))
            val h1Refused          = connectionRefused(h1Port)
            val h2Refused          = connectionRefused(h2Port)
            release.countDown()
            val h1Response         = h1.readResponse()
            val (h2Status, h2Body) = h2.awaitResponse(1)
            val h1Closed           =
              try h1.readByte() == -1
              catch { case _: IOException => true }
            val h2Closed           = h2.awaitClosed()
            val terminated         = handle.awaitShutdown(Duration.ofSeconds(5))
            assertTrue(
              bothStarted,
              handle.bindings.length == 2,
              h1Refused,
              h2Refused,
              h1Response.status == 200,
              h1Response.bodyText == "multi-ok",
              h1Response.header("connection").exists(_.equalsIgnoreCase("close")),
              h2Status == 200,
              h2Body == "multi-ok",
              h1Closed,
              h2Closed,
              terminated,
            )
          } finally {
            release.countDown()
            h1.close()
            h2.close()
            handle.shutdownNowAndWait()
          }
        }
      },
      test("bind failure on a later connector rolls back connectors already bound") {
        ZIO.attemptBlocking {
          val firstPort  = freePort()
          val secondPort = freePort()
          val blocker    = new ServerSocket()
          blocker.bind(new InetSocketAddress("127.0.0.1", secondPort))
          try {
            val connectors = List(
              Connector(bind = BindAddress.localhost(firstPort), protocol = Protocol.H1C()),
              Connector(bind = BindAddress.localhost(secondPort), protocol = Protocol.H2C()),
            )
            val failed     =
              try {
                val handle = LoomServer(connectors.head, connectors.tail *).serve(
                  Routes(Route(RoutePattern.GET, Handler.succeed(Response.ok))),
                  Context.empty,
                )
                try false
                finally handle.shutdownNowAndWait()
              } catch {
                case _: IOException => true
              }
            assertTrue(failed, portIsFree(firstPort))
          } finally blocker.close()
        }
      },
      test("duplicate bindings are rejected before any socket is bound") {
        ZIO.attemptBlocking {
          val port      = freePort()
          val connector = Connector(bind = BindAddress.localhost(port), protocol = Protocol.H1C())
          val duplicate = Connector(bind = BindAddress.localhost(port), protocol = Protocol.H2C())
          val rejected  =
            try {
              val handle = LoomServer(connector, duplicate).serve(
                Routes(Route(RoutePattern.GET, Handler.succeed(Response.ok))),
                Context.empty,
              )
              try false
              finally handle.shutdownNowAndWait()
            } catch {
              case InvalidConnector(ConnectorFailure.BindConflict(_)) => true
              case _                                                  => false
            }
          assertTrue(rejected, portIsFree(port))
        }
      },
      test("concurrent and repeated shutdown calls are idempotent") {
        ZIO.attemptBlocking {
          val connector = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C())
          val handle    = LoomServer(connector).serve(
            Routes(Route(RoutePattern.GET, Handler.succeed(Response.text("ok")))),
            Context.empty,
          )
          val port      = tcpPort(handle, Protocol.H1C())
          val gate      = new CountDownLatch(1)
          val callers   = (1 to 8).map { _ =>
            new Thread(() => {
              gate.await()
              handle.shutdown(Duration.ofSeconds(2))
            })
          }
          try {
            callers.foreach(_.start())
            gate.countDown()
            callers.foreach(_.join(5000))
            val allReturned = callers.forall(!_.isAlive)
            val terminated  = handle.awaitShutdown(Duration.ofSeconds(5))
            handle.shutdown()
            handle.shutdownNow()
            handle.shutdownAndWait()
            handle.close()
            assertTrue(allReturned, terminated, connectionRefused(port), !handle.isRunning)
          } finally handle.shutdownNowAndWait()
        }
      },
      test("shutdownNow force-closes an in-flight connection immediately") {
        ZIO.attemptBlocking {
          val started   = new CountDownLatch(1)
          val release   = new CountDownLatch(1)
          val slow      = Route(
            RoutePattern(Method.GET, "/slow"),
            handler { (_: Request) =>
              started.countDown()
              release.await(30, TimeUnit.SECONDS)
              responseAsResult(Response.ok)
            },
          )
          val connector = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C())
          val handle    = LoomServer(connector).serve(Routes(slow), Context.empty)
          val port      = tcpPort(handle, Protocol.H1C())
          val client    = new RawH1Client(port)
          try {
            client.sendRaw("GET /slow HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            val inHandler  = started.await(5, TimeUnit.SECONDS)
            val begin      = java.lang.System.nanoTime()
            handle.shutdownNow()
            val terminated = handle.awaitShutdown(Duration.ofSeconds(3))
            val elapsedMs  = (java.lang.System.nanoTime() - begin) / 1000000L
            val closed     =
              try client.readByte() == -1
              catch {
                case _: IOException              => true
                case _: java.net.SocketException => true
              }
            assertTrue(inHandler, terminated, elapsedMs < 3000L, closed, connectionRefused(port))
          } finally {
            release.countDown()
            client.close()
            handle.shutdownNowAndWait()
          }
        }
      },
      test("shutdown timeout validation rejects negative values and default is 30s") {
        ZIO.attemptBlocking {
          val connector      = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C())
          val server         = LoomServer(connector)
          val rejectedServer =
            try {
              server.withShutdownTimeout(Duration.ofMillis(-1))
              false
            } catch {
              case _: IllegalArgumentException => true
            }
          val handle         = server.serve(
            Routes(Route(RoutePattern.GET, Handler.succeed(Response.text("ok")))),
            Context.empty,
          )
          try {
            val rejectedShutdown =
              try {
                handle.shutdown(Duration.ofMillis(-1))
                false
              } catch {
                case _: IllegalArgumentException => true
              }
            val rejectedAwait    =
              try {
                handle.awaitShutdown(Duration.ofMillis(-1))
                false
              } catch {
                case _: IllegalArgumentException => true
              }
            val stillRunning     = handle.isRunning
            assertTrue(
              ServerHandle.DefaultShutdownTimeout == Duration.ofSeconds(30),
              rejectedServer,
              rejectedShutdown,
              rejectedAwait,
              stillRunning,
            )
          } finally handle.shutdownNowAndWait()
        }
      },
    ) @@ sequential
}
