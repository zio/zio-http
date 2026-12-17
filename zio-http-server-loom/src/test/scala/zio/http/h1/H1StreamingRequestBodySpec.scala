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
import zio.http.{
  BindAddress,
  Connector,
  Handler,
  Method,
  Middleware,
  Protocol,
  Request,
  RequestBodyException,
  Response,
  Route,
  Routes,
  Status,
  handler,
}

/**
 * Live-wire coverage for streaming HTTP/1.1 request bodies.
 *
 * Bodies stream by default: the handler receives bytes while the peer is still
 * sending, receive memory stays bounded, the framing/status contract (400
 * malformed, 413 over a limit) is preserved, and the connection stays framed
 * for keep-alive after an unread remainder. A head that declares a small
 * `Content-Length` (at most `prefetchThresholdBytes`) is prefetched before
 * dispatch; a declared body over that threshold streams live.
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
    )

  private val okRoute: Route[Any] =
    Route(RoutePattern(Method.GET, "/ok"), handler { (_: Request) => responseAsResult(Response.text("ok")) })

  private def withStreamServer[R](routes: Routes[Any], connector: Connector = h1Connector)(
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    withH1Server(routes, connector)(use)

  /**
   * Connector for the live-streaming expectations: prefetch is disabled so
   * every non-empty body, including a small declared one, reaches the handler
   * while the peer is still uploading.
   */
  private def h1Connector: Connector =
    Connector(
      bind = BindAddress.localhost(0),
      protocol = Protocol.H1C(),
      prefetchThresholdBytes = 0L,
    )

  /** Connector with the production prefetch threshold (64 KiB). */
  private def prefetchConnector(maxPrefetched: Long = Connector.DefaultPrefetchThresholdBytes): Connector =
    Connector(
      bind = BindAddress.localhost(0),
      protocol = Protocol.H1C(),
      prefetchThresholdBytes = maxPrefetched,
    )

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
          ),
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
          ),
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
          ),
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
        ).bodyLimit(8L)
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
      test("a route-level limit rejects a declared body before 100 Continue") {
        val route = Route(
          RoutePattern(Method.POST, "/limited"),
          handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
        ).bodyLimit(8L)
        withStreamServer(Routes(route)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /limited HTTP/1.1\r\nHost: x\r\nContent-Length: 20\r\nExpect: 100-continue\r\n\r\n",
              )
              val response = client.readResponse()
              val closed   = client.readByte()
              assertTrue(response.status == 413, closed == -1)
            } finally client.close()
          }
        }
      },
      test("a custom middleware using mapHandlers preserves the route body limit") {
        val passthrough = new Middleware[Any, Any] {
          def apply(routes: Routes[Any]): Routes[Any] =
            routes.mapHandlers(h =>
              Handler.extracted[Any, Any] { (req, ctx, vars, scope) => h.handle(req, ctx, vars, scope) },
            )
        }
        val routes      = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
          ).bodyLimit(8L),
        ) @@ passthrough
        withStreamServer(routes) { port =>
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
      test("requestDump with includeBody rebuilds a small known body for the handler") {
        val logs   = new java.util.concurrent.CopyOnWriteArrayList[String]()
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/dump"),
            handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
          ),
        ) @@ Middleware.requestDump(logger = s => logs.add(s), includeBody = true)
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val text     = "hello world!"
              client.sendRaw("POST /dump HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\n\r\n" + text)
              val response = client.readResponse()
              val logged   = logs.toArray.exists(_.toString.contains(text))
              assertTrue(response.status == 200, response.bodyText == "12", logged)
            } finally client.close()
          }
        }
      },
      test("responseDump with includeBody rebuilds a small response body without emptying it") {
        val logs   = new java.util.concurrent.CopyOnWriteArrayList[String]()
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/echo"),
            handler { (req: Request) => responseAsResult(Response(status = Status.Ok, body = req.body)) },
          ),
        ) @@ Middleware.responseDump(logger = s => logs.add(s), includeBody = true)
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val text     = "hello dump!!"
              client.sendRaw("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\n\r\n" + text)
              val response = client.readResponse()
              val logged   = logs.toArray.exists(_.toString.contains(text))
              assertTrue(response.status == 200, response.bodyText == text, logged)
            } finally client.close()
          }
        }
      },
      test("returning request.body as the response body forwards the upload") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/forward"),
            handler { (req: Request) => responseAsResult(Response(status = Status.Ok, body = req.body)) },
          ),
          okRoute,
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /forward HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "6\r\nhello \r\n5\r\nworld\r\n0\r\n\r\n",
              )
              val echoed = client.readResponse()
              client.sendRaw("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
              val next   = client.readResponse()
              assertTrue(
                echoed.status == 200,
                echoed.bodyText == "hello world",
                next.status == 200,
                next.bodyText == "ok",
              )
            } finally client.close()
          }
        }
      },
      test("a partially read body returned as the response is empty and the remainder drains cleanly") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/partial-forward"),
            handler { (req: Request) =>
              req.body.toStream.take(2).runCollect match {
                case Right(_)         => ()
                case Left(impossible) => throw impossible
              }
              responseAsResult(Response(status = Status.Ok, body = req.body))
            },
          ),
          okRoute,
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = byte(8)
              client.sendRaw("POST /partial-forward HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\n")
              client.sendRaw(body)
              val response = client.readResponse()
              client.sendRaw("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
              val next     = client.readResponse()
              assertTrue(
                response.status == 200,
                response.bodyText == "",
                next.status == 200,
                next.bodyText == "ok",
              )
            } finally client.close()
          }
        }
      },
      test("a handler that catches TooLarge and returns request.body still answers 413 and closes") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) =>
              try {
                req.body.toChunk
                responseAsResult(Response.ok)
              } catch {
                case _: RequestBodyException.TooLarge =>
                  responseAsResult(Response(status = Status.Ok, body = req.body))
                case other                            => throw other
              }
            },
          ).bodyLimit(8L),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /limited HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "4\r\nabcd\r\n4\r\nefgh\r\n4\r\nijkl\r\n0\r\n\r\n",
              )
              val response = client.readResponse()
              val closed   = client.readByte()
              assertTrue(response.status == 413, closed == -1)
            } finally client.close()
          }
        }
      },
      test("a streamed body ending at the decoder buffer boundary leaves keep-alive usable") {
        val routes = Routes(countingRoute("/count"), okRoute)
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body  = byte(64 * 1024)
              client.sendRaw("POST /count HTTP/1.1\r\nHost: x\r\nContent-Length: 65536\r\n\r\n")
              client.sendRaw(body)
              val first = client.readResponse()
              client.sendRaw("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
              val next  = client.readResponse()
              assertTrue(first.status == 200, first.bodyText == "65536", next.status == 200, next.bodyText == "ok")
            } finally client.close()
          }
        }
      },
      test("a large chunked body streams before its chunk completes") {
        val firstSeen = new CountDownLatch(1)
        val routes    = Routes(
          Route(
            RoutePattern(Method.POST, "/big"),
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
          ),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /big HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n4000\r\n")
              client.sendRaw(byte(1024))
              val sawFirst = firstSeen.await(5, TimeUnit.SECONDS)
              client.sendRaw(byte(15360))
              client.sendRaw("\r\n0\r\n\r\n")
              val response = client.readResponse()
              assertTrue(
                sawFirst,
                response.status == 200,
                response.bodyText == "16384",
              )
            } finally client.close()
          }
        }
      },
      test("a route-level limit stops a chunked body at the crossing chunk with 413") {
        val route = Route(
          RoutePattern(Method.POST, "/limited"),
          handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
        ).bodyLimit(8L)
        withStreamServer(Routes(route)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /limited HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "4\r\nabcd\r\n4\r\nefgh\r\n4\r\nijkl\r\n0\r\n\r\n",
              )
              val response = client.readResponse()
              val closed   = client.readByte()
              assertTrue(response.status == 413, closed == -1)
            } finally client.close()
          }
        }
      },
      test("a body within the route-level limit is served") {
        val route = Route(
          RoutePattern(Method.POST, "/limited"),
          handler { (req: Request) => responseAsResult(Response.text(countBody(req).toString)) },
        ).bodyLimit(8L)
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
      test("a declared content-length is visible whether the body streams or is chunked") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/declared"),
            handler { (req: Request) => responseAsResult(Response.text(bodyLength(req) + ":" + countBody(req))) },
          ),
          Route(
            RoutePattern(Method.POST, "/chunked"),
            handler { (req: Request) => responseAsResult(Response.text(bodyLength(req) + ":" + countBody(req))) },
          ),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = byte(12)
              client.sendRaw("POST /declared HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\n\r\n")
              client.sendRaw(body)
              val declared = client.readResponse()
              client.sendRaw(
                "POST /chunked HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "c\r\n" + new String(body, StandardCharsets.ISO_8859_1) + "\r\n0\r\n\r\n",
              )
              val chunked  = client.readResponse()
              assertTrue(declared.bodyText == "12:12", chunked.bodyText == "unknown:12")
            } finally client.close()
          }
        }
      },
      test("a declared body within the prefetch threshold is buffered before the handler starts") {
        val handlerStarted = new CountDownLatch(1)
        val routes         = Routes(
          Route(
            RoutePattern(Method.POST, "/prefetched"),
            handler { (req: Request) =>
              handlerStarted.countDown()
              responseAsResult(Response.text(bodyLength(req) + ":" + req.body.toChunk.length))
            },
          ),
        )
        withStreamServer(routes, prefetchConnector()) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /prefetched HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\n\r\n")
              // Half the body only: a prefetching engine must not dispatch
              // until the declared length is complete.
              client.sendRaw(byte(6))
              val dispatchedEarly = handlerStarted.await(500, TimeUnit.MILLISECONDS)
              client.sendRaw(byte(6))
              val complete        = client.readResponse()
              assertTrue(
                !dispatchedEarly,
                complete.status == 200,
                complete.bodyText == "12:12",
              )
            } finally client.close()
          }
        }
      },
      test("a declared body over the prefetch threshold streams live") {
        val firstSeen = new CountDownLatch(1)
        val routes    = Routes(
          Route(
            RoutePattern(Method.POST, "/streamed"),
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
          ),
        )
        withStreamServer(routes, prefetchConnector(maxPrefetched = 8L)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /streamed HTTP/1.1\r\nHost: x\r\nContent-Length: 16\r\n\r\n")
              client.sendRaw(byte(1))
              val sawFirst = firstSeen.await(5, TimeUnit.SECONDS)
              client.sendRaw(byte(15))
              val response = client.readResponse()
              assertTrue(sawFirst, response.status == 200, response.bodyText == "16")
            } finally client.close()
          }
        }
      },
      test("request-body limit failures surface to the handler as RequestBodyException") {
        val seen   = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) =>
              try {
                req.body.toChunk
                responseAsResult(Response.ok)
              } catch {
                case e: Throwable =>
                  seen.set(e)
                  throw e
              }
            },
          ).bodyLimit(8L),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /limited HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "c\r\nabcdefghijkl\r\n0\r\n\r\n",
              )
              val response = client.readResponse()
              val closed   = client.readByte()
              val error    = seen.get()
              assertTrue(
                response.status == 413,
                closed == -1,
                error.isInstanceOf[RequestBodyException.TooLarge],
              )
            } finally client.close()
          }
        }
      },
      test("a zero-length body is served with zero bytes") {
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
      test("a Content-Length: 0 body reports length 0 and yields no bytes") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/zero"),
            handler { (req: Request) =>
              responseAsResult(Response.text(bodyLength(req) + ":" + countBody(req)))
            },
          ),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /zero HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n")
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "0:0")
            } finally client.close()
          }
        }
      },
      test("a prefetched request body is one-shot: a second read sees the end") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/twice"),
            handler { (req: Request) =>
              val first  = req.body.toChunk
              val second = req.body.toChunk
              responseAsResult(Response.text(s"${first.length}:${second.length}"))
            },
          ),
        )
        withStreamServer(routes, prefetchConnector()) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = byte(8)
              client.sendRaw("POST /twice HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\n")
              client.sendRaw(body)
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "8:0")
            } finally client.close()
          }
        }
      },
      test("a streamed declared request body is one-shot: a second read sees the end") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/twice"),
            handler { (req: Request) =>
              val first  = req.body.toChunk
              val second = req.body.toChunk
              responseAsResult(Response.text(s"${first.length}:${second.length}"))
            },
          ),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = byte(8)
              client.sendRaw("POST /twice HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\n")
              client.sendRaw(body)
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "8:0")
            } finally client.close()
          }
        }
      },
      test("a chunked request body is one-shot: a second read sees the end") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/twice"),
            handler { (req: Request) =>
              val first  = req.body.toChunk
              val second = req.body.toChunk
              responseAsResult(Response.text(s"${first.length}:${second.length}"))
            },
          ),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /twice HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "4\r\nabcd\r\n4\r\nefgh\r\n0\r\n\r\n",
              )
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "8:0")
            } finally client.close()
          }
        }
      },
      test("a chunked body whose data terminator CRLF is split across reads decodes") {
        withStreamServer(Routes(countingRoute("/count"))) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /count HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nab")
              client.sendRaw("cd\r")
              client.sendRaw("\n0\r\n\r\n")
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "4")
            } finally client.close()
          }
        }
      },
      test("requestDump and responseDump forward a chunked body through middleware wrappers") {
        val requestLogs  = new java.util.concurrent.CopyOnWriteArrayList[String]()
        val responseLogs = new java.util.concurrent.CopyOnWriteArrayList[String]()
        val routes       = Routes(
          Route(
            RoutePattern(Method.POST, "/echo"),
            handler { (req: Request) =>
              responseAsResult(Response(status = Status.Ok, body = req.body))
            },
          ),
        ) @@ Middleware.requestDump(logger = s => requestLogs.add(s), includeBody = true) @@
          Middleware.responseDump(logger = s => responseLogs.add(s), includeBody = true)
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n",
              )
              val response   = client.readResponse()
              val reqLogged  = requestLogs.toArray.exists(_.toString.contains("hello world"))
              val respLogged = responseLogs.toArray.exists(_.toString.contains("hello world"))
              assertTrue(response.status == 200, response.bodyText == "hello world", reqLogged, respLogged)
            } finally client.close()
          }
        }
      },
      test("malformed chunk framing surfaces to the handler as RequestBodyException.Malformed") {
        val seen   = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/malformed"),
            handler { (req: Request) =>
              try {
                req.body.toChunk
                responseAsResult(Response.ok)
              } catch {
                case e: Throwable =>
                  seen.set(e)
                  throw e
              }
            },
          ),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /malformed HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabcXX\r\n0\r\n\r\n",
              )
              val response = client.readResponse()
              val closed   = client.readByte()
              val error    = seen.get()
              assertTrue(
                response.status == 400,
                closed == -1,
                error != null,
                error.isInstanceOf[RequestBodyException.Malformed],
              )
            } finally client.close()
          }
        }
      },
      test("a vanished peer while the handler reads surfaces RequestBodyException.Aborted") {
        val seen   = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
        val latch  = new CountDownLatch(1)
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/abort"),
            handler { (req: Request) =>
              try {
                req.body.toChunk
                responseAsResult(Response.ok)
              } catch {
                case e: Throwable =>
                  seen.set(e)
                  latch.countDown()
                  throw e
              }
            },
          ),
        )
        withStreamServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            client.sendRaw("POST /abort HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\n")
            client.sendRaw(byte(3))
            client.close()
            val caught = latch.await(5, TimeUnit.SECONDS)
            val error  = seen.get()
            assertTrue(caught, error != null, error.isInstanceOf[RequestBodyException.Aborted])
          }
        }
      },
    ) @@ sequential
}
