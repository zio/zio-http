package zio.http.h1

import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h1.H1RawClientFixture._
import zio.http.{BindAddress, Connector, Method, Protocol, Request, Response, Route, Routes, Status, handler}

/**
 * Live-wire coverage for streaming HTTP/1.1 request bodies.
 *
 * A route opted in with `Route#streamBody` must hand the handler bytes while
 * the peer is still sending, keep receive memory bounded to one chunk, preserve
 * the buffered path's framing/status contract (400 malformed, 413 over a
 * limit), and leave the connection framed for keep-alive after an unread
 * remainder.
 */
object H1StreamingRequestBodySpec extends ZIOSpecDefault {

  private def bytes(text: String): Array[Byte] = text.getBytes(StandardCharsets.UTF_8)

  private def byte(n: Int): Array[Byte] = Array.fill[Byte](n)(0x41.toByte)

  private def countBody(req: Request): Long = {
    var total = 0L
    req.body.toStream.runForeach { _ => total += 1L } match {
      case Right(_)         => total
      case Left(impossible) => throw impossible
    }
  }

  private def bodyLength(req: Request): String =
    req.body.length.toOption.map(_.toString).getOrElse("unknown")

  private def countingRoute(path: String): Route[Any] =
    Route(
      RoutePattern(Method.POST, path),
      handler { (req: Request) =>
        responseAsResult(Response.text(countBody(req).toString))
      },
    ).streamBody

  private val okRoute: Route[Any] =
    Route(RoutePattern(Method.GET, "/ok"), handler { (_: Request) => responseAsResult(Response.text("ok")) })

  private def withStreamServer[R](routes: Routes[Any], connector: Connector = h1Connector)(
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    withH1Server(routes, connector)(use)

  private def h1Connector: Connector =
    Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C())

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1StreamingRequestBodySpec")(
      test("the handler sees the first body bytes before the peer sends the last ones") {
        val firstSeen = new CountDownLatch(1)
        val routes    = Routes(
          Route(
            RoutePattern(Method.POST, "/latch"),
            handler { (req: Request) =>
              var total = 0L
              req.body.toStream.runForeach { _ =>
                total += 1L
                if (total == 1L) firstSeen.countDown()
              } match {
                case Right(_)         => responseAsResult(Response.text(total.toString))
                case Left(impossible) => throw impossible
              }
            },
          ).streamBody,
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /latch HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\n")
              client.sendRaw(Array[Byte](1, 2, 3))
              // A buffering engine could not run the handler before the peer
              // ends the body, so this latch would time out.
              val sawFirst = firstSeen.await(5, TimeUnit.SECONDS)
              client.sendRaw(Array[Byte](4, 5, 6, 7, 8))
              val response = client.readResponse()
              assertTrue(sawFirst, response.status == 200, response.bodyText == "8")
            } finally client.close()
          }
        }
      },
      test("a chunked request body is streamed chunk by chunk") {
        withStreamServer(Routes(countingRoute("/count"))) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /count HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n",
              )
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "11")
            } finally client.close()
          }
        }
      },
      test("a handler that ignores the body leaves the connection framed for the next request") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/ignore"),
            handler { (_: Request) => responseAsResult(Response.text("ignored")) },
          ).streamBody,
          okRoute,
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body    = byte(1024)
              client.sendRaw(
                "POST /ignore HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length + "\r\n\r\n",
              )
              client.sendRaw(body)
              val ignored = client.readResponse()
              client.sendRaw("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
              val next    = client.readResponse()
              assertTrue(
                ignored.status == 200,
                ignored.bodyText == "ignored",
                next.status == 200,
                next.bodyText == "ok",
              )
            } finally client.close()
          }
        }
      },
      test("a handler that stops reading early still drains and keeps the connection usable") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/partial"),
            handler { (req: Request) =>
              val read = req.body.toStream.take(3).runCollect match {
                case Right(chunk)     => chunk.length
                case Left(impossible) => throw impossible
              }
              responseAsResult(Response.text(read.toString))
            },
          ).streamBody,
          okRoute,
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body    = byte(32)
              client.sendRaw("POST /partial HTTP/1.1\r\nHost: x\r\nContent-Length: 32\r\n\r\n")
              client.sendRaw(body)
              val partial = client.readResponse()
              client.sendRaw("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
              val next    = client.readResponse()
              assertTrue(partial.bodyText == "3", next.bodyText == "ok")
            } finally client.close()
          }
        }
      },
      test("pipelined requests after a streamed body are served in order") {
        val routes = Routes(countingRoute("/count"), okRoute)
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /count HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello" +
                  "GET /ok HTTP/1.1\r\nHost: x\r\n\r\n",
              )
              val first  = client.readResponse()
              val second = client.readResponse()
              assertTrue(first.bodyText == "5", second.bodyText == "ok")
            } finally client.close()
          }
        }
      },
      test("Expect: 100-continue is answered before the handler pulls the body") {
        withStreamServer(Routes(countingRoute("/count"))) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /count HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\n",
              )
              val interim  = client.readHeadLine()
              val blank    = client.readHeadLine()
              client.sendRaw("hello")
              val response = client.readResponse()
              assertTrue(
                interim == "HTTP/1.1 100 Continue",
                blank.isEmpty,
                response.status == 200,
                response.bodyText == "5",
              )
            } finally client.close()
          }
        }
      },
      test("a chunked body over maxRequestBodySize answers 413 and closes") {
        val connector = h1Connector.copy(maxRequestBodySize = 64L)
        withStreamServer(Routes(countingRoute("/count")), connector) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /count HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "32\r\n" + new String(byte(50), StandardCharsets.ISO_8859_1) + "\r\n" +
                  "32\r\n" + new String(byte(50), StandardCharsets.ISO_8859_1) + "\r\n" +
                  "0\r\n\r\n",
              )
              val response = client.readResponse()
              val closed   = client.readByte()
              assertTrue(response.status == 413, closed == -1)
            } finally client.close()
          }
        }
      },
      test("a route-level limit rejects a declared body at the head with 413") {
        val route = Route(
          RoutePattern(Method.POST, "/limited"),
          handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
        ).streamBody(8L)
        withStreamServer(Routes(route)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /limited HTTP/1.1\r\nHost: x\r\nContent-Length: 20\r\n\r\n")
              val response = client.readResponse()
              val closed   = client.readByte()
              assertTrue(response.status == 413, closed == -1)
            } finally client.close()
          }
        }
      },
      test("a route-level limit stops a chunked body at the crossing chunk with 413") {
        val route = Route(
          RoutePattern(Method.POST, "/limited"),
          handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
        ).streamBody(8L)
        withStreamServer(Routes(route)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /limited HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "4\r\nabcd\r\n4\r\nefgh\r\n4\r\nijkl\r\n0\r\n\r\n",
              )
              val response = client.readResponse()
              assertTrue(response.status == 413)
            } finally client.close()
          }
        }
      },
      test("a body within the route-level limit is served") {
        val route = Route(
          RoutePattern(Method.POST, "/limited"),
          handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
        ).streamBody(8L)
        withStreamServer(Routes(route)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /limited HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n")
              client.sendRaw("8\r\nabcdefgh\r\n0\r\n\r\n")
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "8")
            } finally client.close()
          }
        }
      },
      test("Stream reports an unknown body length while Buffer keeps it known") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/buffered"),
            handler { (req: Request) => responseAsResult(Response.text(bodyLength(req))) },
          ),
          Route(
            RoutePattern(Method.POST, "/stream"),
            handler { (req: Request) => responseAsResult(Response.text(bodyLength(req))) },
          ).streamBody,
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = byte(12)
              client.sendRaw("POST /buffered HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\n\r\n")
              client.sendRaw(body)
              val buffered = client.readResponse()
              client.sendRaw("POST /stream HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\n\r\n")
              client.sendRaw(body)
              val streamed = client.readResponse()
              assertTrue(buffered.bodyText == "12", streamed.bodyText == "unknown")
            } finally client.close()
          }
        }
      },
      test("a stream route with a zero-length body behaves like a buffered request") {
        withStreamServer(Routes(countingRoute("/count"))) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /count HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n")
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "0")
            } finally client.close()
          }
        }
      },
    ) @@ sequential
}
