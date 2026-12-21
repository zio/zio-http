package zio.http.h1

import java.net.{ConnectException, InetSocketAddress, Socket}
import java.time.Duration
import java.util.concurrent.{CountDownLatch, TimeUnit}

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h1.H1RawClientFixture.RawH1Client
import zio.http.{
  BindAddress,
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
 * Graceful H1 drain against a real LoomServer on loopback:
 *   - an in-flight request finishes after shutdown while new connections are
 *     refused, with `Connection: close` pinned;
 *   - idle keep-alive connections close promptly;
 *   - unread request bodies are drained/discarded under existing framing rules;
 *   - a bounded shutdown timeout force-closes a stuck connection.
 */
object H1DrainIntegrationSpec extends ZIOSpecDefault {

  private val OkRoutes: Routes[Any] = Routes(
    Route(
      RoutePattern.GET,
      handler { (_: Request) =>
        responseAsResult(Response(status = Status.Ok, body = zio.http.Body.fromString("ok")))
      },
    ),
  )

  private def startServer(routes: Routes[Any], connector: Connector): (Int, ServerHandle) = {
    val handle = LoomServer(connector).serve(routes, Context.empty)
    val port   = handle.bindings.head.address match {
      case BoundAddress.Tcp(_, p) => p
      case other                  => throw new AssertionError("Expected TCP binding but found: " + other)
    }
    (port, handle)
  }

  private def newConnectionRefused(port: Int): Boolean =
    try {
      val socket = new Socket()
      try {
        socket.connect(new InetSocketAddress("127.0.0.1", port), 500)
        false
      } finally socket.close()
    } catch {
      case _: ConnectException => true
    }

  private def readClosed(client: RawH1Client): Boolean =
    try client.readByte() == -1
    catch {
      case _: java.io.IOException      => true
      case _: java.net.SocketException => true
    }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1DrainIntegrationSpec")(
      test("in-flight request finishes after shutdown with Connection: close while new connections are refused") {
        ZIO.attemptBlocking {
          val started        = new CountDownLatch(1)
          val release        = new CountDownLatch(1)
          val slowRoute      = Route(
            RoutePattern(Method.GET, "/slow"),
            handler { (_: Request) =>
              started.countDown()
              release.await(10, TimeUnit.SECONDS)
              responseAsResult(Response(status = Status.Ok, body = zio.http.Body.fromString("finished")))
            },
          )
          val (port, handle) =
            startServer(Routes(slowRoute), Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C()))
          val client         = new RawH1Client(port)
          try {
            client.sendRaw("GET /slow HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            val inHandler  = started.await(5, TimeUnit.SECONDS)
            handle.shutdown(Duration.ofSeconds(10))
            val refused    = newConnectionRefused(port)
            release.countDown()
            val response   = client.readResponse()
            val eof        = readClosed(client)
            val terminated = handle.awaitShutdown(Duration.ofSeconds(5))
            assertTrue(
              inHandler,
              refused,
              response.status == 200,
              response.bodyText == "finished",
              response.header("connection").exists(_.equalsIgnoreCase("close")),
              eof,
              terminated,
            )
          } finally {
            release.countDown()
            client.close()
            handle.shutdownNowAndWait()
          }
        }
      },
      test("idle keep-alive connection closes promptly on graceful shutdown") {
        ZIO.attemptBlocking {
          val (port, handle) =
            startServer(OkRoutes, Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C()))
          val client         = new RawH1Client(port)
          try {
            client.sendRaw("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            val first      = client.readResponse()
            val begin      = java.lang.System.nanoTime()
            handle.shutdown(Duration.ofSeconds(5))
            val terminated = handle.awaitShutdown(Duration.ofSeconds(2))
            val elapsedMs  = (java.lang.System.nanoTime() - begin) / 1000000L
            val eof        = readClosed(client)
            assertTrue(first.status == 200, terminated, elapsedMs < 2000L, eof)
          } finally {
            client.close()
            handle.shutdownNowAndWait()
          }
        }
      },
      test("in-flight request with an unread streaming body drains the body and closes cleanly") {
        ZIO.attemptBlocking {
          val started        = new CountDownLatch(1)
          val release        = new CountDownLatch(1)
          val ignoreBody     = Route(
            RoutePattern(Method.POST, "/ignore"),
            handler { (_: Request) =>
              started.countDown()
              release.await(10, TimeUnit.SECONDS)
              responseAsResult(Response(status = Status.Ok, body = zio.http.Body.fromString("done")))
            },
          )
          val connector      =
            Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C(), prefetchThresholdBytes = 0L)
          val (port, handle) = startServer(Routes(ignoreBody), connector)
          val client         = new RawH1Client(port)
          try {
            client.sendRaw(
              "POST /ignore HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 4\r\n\r\nabcd",
            )
            val inHandler = started.await(5, TimeUnit.SECONDS)
            handle.shutdown(Duration.ofSeconds(10))
            release.countDown()
            val response  = client.readResponse()
            val eof       = readClosed(client)
            assertTrue(
              inHandler,
              response.status == 200,
              response.bodyText == "done",
              response.header("connection").exists(_.equalsIgnoreCase("close")),
              eof,
            )
          } finally {
            release.countDown()
            client.close()
            handle.shutdownNowAndWait()
          }
        }
      },
      test("bounded shutdown timeout force-closes a stuck H1 connection") {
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
            startServer(Routes(stuck), Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C()))
          val client         = new RawH1Client(port)
          try {
            client.sendRaw("GET /stuck HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            val inHandler  = started.await(5, TimeUnit.SECONDS)
            val begin      = java.lang.System.nanoTime()
            handle.shutdown(Duration.ofMillis(200))
            val terminated = handle.awaitShutdown(Duration.ofSeconds(5))
            val elapsedMs  = (java.lang.System.nanoTime() - begin) / 1000000L
            val closed     = readClosed(client)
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
