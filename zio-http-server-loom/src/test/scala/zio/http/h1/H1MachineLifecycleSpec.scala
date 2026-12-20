package zio.http.h1

import zio._
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h1.H1RawClientFixture._
import zio.http.{BindAddress, Body, Connector, Protocol, Request, Response, Route, Routes, Status, handler}

/**
 * The request lifecycle applied from machine `Out` on a live connection:
 * `Continue100` ordering, trailer write-back, the single clean close after a
 * poison, and the 404/413 discard paths.
 *
 * Every case drives real sockets so the wire order (interim before body, one
 * final response, one close) is what is asserted - not the internal state.
 */
object H1MachineLifecycleSpec extends ZIOSpecDefault {

  private val counter = new java.util.concurrent.atomic.AtomicInteger(0)

  private def routes: Routes[Any] = Routes(
    Route(
      RoutePattern.GET,
      handler { (_: Request) =>
        counter.incrementAndGet()
        responseAsResult(Response(status = Status.Ok, body = Body.fromString("ok")))
      },
    ),
    Route(
      RoutePattern(zio.http.Method.POST, "/echo"),
      handler { (req: Request) =>
        counter.incrementAndGet()
        responseAsResult(Response(status = Status.Ok, body = Body.fromChunk(req.body.toChunk)))
      },
    ),
  )

  private def smallBodyConnector: Connector =
    Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C(), maxRequestBodySize = 8L)

  /** Reads one interim response head (status line + headers + blank line). */
  private def readInterimHead(client: RawH1Client): String = {
    val buf  = new StringBuilder
    var done = false
    while (!done) {
      val b = client.readByte()
      if (b < 0) done = true
      else {
        buf.append(b.toChar)
        done = buf.length >= 4 &&
          buf.charAt(buf.length - 4) == '\r' && buf.charAt(buf.length - 3) == '\n' &&
          buf.charAt(buf.length - 2) == '\r' && buf.charAt(buf.length - 1) == '\n'
      }
    }
    buf.toString
  }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1MachineLifecycleSpec")(
      suite("Out.Continue100 ordering")(
        test("the interim is sent before the body arrives and exactly once") {
          withH1Server(routes) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw(
                  "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\n",
                )
                val interim  = readInterimHead(client)
                client.sendRaw("hello")
                val response = client.readResponse()
                val followUp = client.sendRaw("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                val after    = client.readResponse()
                assertTrue(
                  interim == "HTTP/1.1 100 Continue\r\n\r\n",
                  response.status == 200,
                  response.bodyText == "hello",
                  response.header("transfer-encoding").isEmpty,
                  followUp == (),
                  after.status == 200,
                  after.bodyText == "ok",
                  counter.get() == 2,
                )
              } finally client.close()
            }
          }
        },
        test("a chunked Expect body gets its interim before the first chunk") {
          withH1Server(routes) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw(
                  "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\nTransfer-Encoding: chunked\r\n\r\n",
                )
                val interim  = readInterimHead(client)
                client.sendRaw("5\r\nhello\r\n0\r\n\r\n")
                val response = client.readResponse()
                assertTrue(
                  interim == "HTTP/1.1 100 Continue\r\n\r\n",
                  response.status == 200,
                  response.bodyText == "hello",
                  counter.get() == 1,
                )
              } finally client.close()
            }
          }
        },
        test("a bodyless Expect request gets no interim") {
          withH1Server(routes) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\n\r\n")
                val response = client.readResponse()
                assertTrue(response.status == 200, response.bodyText == "ok", counter.get() == 1)
              } finally client.close()
            }
          }
        },
        test("an over-cap Expect body is rejected with no interim and no dispatch") {
          withH1Server(routes, smallBodyConnector) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw(
                  "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\nContent-Length: 100\r\n\r\n",
                )
                val response = client.readResponse()
                val eof      = client.readByte()
                assertTrue(response.status == 413, eof == -1, counter.get() == 0)
              } finally client.close()
            }
          }
        },
      ),
      suite("trailers and EndStream")(
        test("a trailer-carrying chunked request is served, drops the trailers and stays in sync") {
          withH1Server(routes) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw(
                  "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
                    "5\r\nhello\r\n0\r\nX-Sum: 1\r\n\r\n",
                )
                val response = client.readResponse()
                client.sendRaw("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                val followUp = client.readResponse()
                assertTrue(
                  response.status == 200,
                  response.bodyText == "hello",
                  response.header("trailer").isEmpty,
                  followUp.status == 200,
                  followUp.bodyText == "ok",
                  counter.get() == 2,
                )
              } finally client.close()
            }
          }
        },
      ),
      suite("single clean close")(
        test("a machine-detected framing failure answers once with 400 and closes once") {
          withH1Server(routes) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw(
                  "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n",
                )
                val response = client.readResponse()
                val closed   = client.readByte()
                val again    =
                  try client.readResponse().status.toString
                  catch { case _: java.io.EOFException => "closed" }
                assertTrue(
                  response.status == 400,
                  response.header("connection").contains("close"),
                  closed == -1,
                  again == "closed",
                  counter.get() == 0,
                )
              } finally client.close()
            }
          }
        },
        test("an over-cap chunked body answers 413 once, closes, and never serves an over-limit body") {
          withH1Server(routes, smallBodyConnector) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                // 5 bytes then 5 more: the second chunk crosses the 8-byte cap.
                // Streaming dispatch starts at the head; the handler's body
                // read fails at the crossing chunk before those over-limit
                // bytes are handed out, and the transport answers 413 once and
                // closes.
                client.sendRaw(
                  "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n" +
                    "5\r\nhello\r\n5\r\nworld\r\n0\r\n\r\n",
                )
                val response = client.readResponse()
                val eof      = client.readByte()
                assertTrue(
                  response.status == 413,
                  response.header("connection").contains("close"),
                  eof == -1,
                  counter.get() == 1,
                )
              } finally client.close()
            }
          }
        },
      ),
      suite("discard paths")(
        test("a 404 with a chunked body discards it and serves the next request") {
          withH1Server(routes) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw(
                  "POST /missing HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n" +
                    "5\r\nhello\r\n0\r\n\r\n" +
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
                )
                val notFound = client.readResponse()
                val followUp = client.readResponse()
                assertTrue(
                  notFound.status == 404,
                  followUp.status == 200,
                  followUp.bodyText == "ok",
                  counter.get() == 1,
                )
              } finally client.close()
            }
          }
        },
        test("a 404 with a fixed body discards it and serves the next request") {
          withH1Server(routes) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                client.sendRaw(
                  "POST /missing HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 5\r\n\r\nhello" +
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
                )
                val notFound = client.readResponse()
                val followUp = client.readResponse()
                assertTrue(
                  notFound.status == 404,
                  followUp.status == 200,
                  counter.get() == 1,
                )
              } finally client.close()
            }
          }
        },
        test("an over-cap fixed body is rejected at the head before its bytes are read") {
          withH1Server(routes, smallBodyConnector) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                counter.set(0)
                // Head only: the engine must answer 413 and close without
                // waiting for the 100 bytes it would never read.
                client.sendRaw("POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 100\r\n\r\n")
                val response = client.readResponse()
                val eof      = client.readByte()
                assertTrue(response.status == 413, eof == -1, counter.get() == 0)
              } finally client.close()
            }
          }
        },
      ),
    ) @@ sequential
}
