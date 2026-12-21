package zio.http.h2

import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.collection.mutable

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.mux.MuxEmpty
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h2.H2Frame._
import zio.http.h2.hpack.HeaderField
import zio.http.{
  BindAddress,
  BoundAddress,
  Connector,
  Handler,
  LoomServer,
  Method,
  Request,
  RequestBodyException,
  Response,
  Route,
  Routes,
  Status,
  handler,
}

/**
 * Streaming H2 request bodies over a real loopback server: bodies stream by
 * default, so a handler receives bytes while the peer is still sending, receive
 * memory stays bounded by the flow-control window, siblings stay alive, and the
 * engine preserves framing/reset codes. A head declaring a small
 * `Content-Length` (at most `prefetchThresholdBytes`) is prefetched before
 * dispatch.
 */
object H2StreamingRequestBodySpec extends ZIOSpecDefault {

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2StreamingRequestBodySpec")(
      test("chunk boundaries do not change the bytes or the length the handler sees") {
        withServer(digestRoutes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val body     = bytes(16000) { i => (i % 251).toByte }
              val arrays   = body.toArray
              var sum      = 0L
              var index    = 0
              while (index < arrays.length) {
                sum = (sum * 31L + (arrays(index).toInt & 0xff)) & 0x7fffffffL
                index += 1
              }
              val expected = s"${arrays.length}:$sum"
              val single   =
                client.post(streamId = 1, path = "/digest", chunks = Seq(body), declared = Some(body.length.toLong))
              val split    =
                client.post(
                  streamId = 3,
                  path = "/digest",
                  chunks = arrays.grouped(37).map(a => Chunk.fromArray(a)).toSeq,
                  declared = None,
                )
              assertTrue(
                single == Outcome.Response(200, expected),
                split == Outcome.Response(200, expected),
              )
            } finally client.close()
          }
        }
      },
      test("the handler sees the first body bytes before the peer sends the last frame") {
        val firstSeen = new CountDownLatch(1)
        val routes    = Routes(
          Route(
            RoutePattern(Method.POST, "/first"),
            handler { (req: Request) =>
              var first = true
              req.body.toStream.runForeach { _ =>
                if (first) {
                  first = false
                  firstSeen.countDown()
                }
              } match {
                case Right(_)         => responseAsResult(Response.text("drained"))
                case Left(impossible) => throw impossible
              }
            },
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/first", streamId = 1, endStream = false, declared = Some(8L))
              client.sendData(1, Chunk.fromArray(Array[Byte](1, 2, 3)), endStream = false)
              // If the engine buffered the whole body before dispatch, this
              // would time out: the handler cannot run until the peer ends.
              val sawFirst = firstSeen.await(5, TimeUnit.SECONDS)
              client.sendData(1, Chunk.fromArray(Array[Byte](4, 5, 6, 7, 8)), endStream = true)
              val response = client.await(1)
              assertTrue(sawFirst, response == Outcome.Response(200, "drained"))
            } finally client.close()
          }
        }
      },
      test("a slow consumer stops the stream window, emits no RST, and credits the connection window") {
        val slowStarted = new CountDownLatch(1)
        val slowRelease = new CountDownLatch(1)
        val routes      = Routes(
          Route(
            RoutePattern(Method.POST, "/slow"),
            handler { (req: Request) =>
              slowStarted.countDown()
              // Held until the client has observed the paused consumer state.
              slowRelease.await(5, TimeUnit.SECONDS)
              responseAsResult(Response.text(countBytes(req).toString))
            },
          ),
          Route(
            RoutePattern(Method.POST, "/sibling"),
            handler { (req: Request) =>
              responseAsResult(Response.text(countBytes(req).toString))
            },
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val chunk            = bytes(12000) { i => (i % 97).toByte }
              client.sendHeaders("POST", "/slow", streamId = 1, endStream = false, declared = Some(60000L))
              // 4 x 12000 = 48000, inside the peer's 65535 stream window.
              var i                = 0
              while (i < 4) {
                client.sendData(1, chunk, endStream = false)
                i += 1
              }
              assertTrue(slowStarted.await(5, TimeUnit.SECONDS))
              // While the handler is held, the server must credit the
              // connection window (queued bytes) but must not credit the
              // stream window (nothing has been pulled). Wait for the
              // connection credit up to a bounded deadline.
              val connectionReady  =
                client.pumpUntil(3000)(client.windowUpdatesFor(0).sum >= FlowController.ConnectionCreditThreshold)
              val connectionCredit = client.windowUpdatesFor(0).sum
              val streamCredit     = client.windowUpdatesFor(1).sum
              // A sibling stream with its own small body completes while the
              // slow consumer is paused: it did not stall the connection.
              client.sendHeaders("POST", "/sibling", streamId = 3, endStream = false, declared = Some(4L))
              client.sendData(3, Chunk.fromArray(Array[Byte](7, 7, 7, 7)), endStream = true)
              val sibling          = client.await(3, timeoutMs = 3000)
              // Release the handler and finish the slow body.
              slowRelease.countDown()
              client.sendData(1, Chunk.fromArray(chunk.toArray.take(12000)), endStream = true)
              val slow             = client.await(1, timeoutMs = 10000)
              assertTrue(
                connectionReady,
                connectionCredit >= FlowController.ConnectionCreditThreshold,
                streamCredit == 0,
                client.resetsFor(1).isEmpty,
                sibling == Outcome.Response(200, "4"),
                slow == Outcome.Response(200, "60000"),
              )
            } finally client.close()
          }
        }
      },
      test("an over-cap body resets mid-stream with FLOW_CONTROL_ERROR and the connection survives") {
        withServer(countRoutes, maxBody = 4096L) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/count", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(4096)(_ => 0x41.toByte), endStream = false)
              client.sendData(1, bytes(4096)(_ => 0x42.toByte), endStream = true)
              val reset   = client.await(1) match {
                case Outcome.Reset(code) => code
                case other               => throw new AssertionError("expected a reset, got " + other)
              }
              val sibling =
                client.post(streamId = 3, path = "/count", chunks = Seq(bytes(8)(_ => 0x43.toByte)), declared = None)
              assertTrue(reset == H2Error.Code.FLOW_CONTROL_ERROR, sibling == Outcome.Response(200, "8"))
            } finally client.close()
          }
        }
      },
      test("a peer abort while the handler is reading closes only that stream") {
        withServer(abortRoutes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/abort", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(100)(_ => 0x44.toByte), endStream = false)
              client.sendFrame(RstStream(1, H2Error.Code.CANCEL))
              val sibling = client.get(3, "/ok")
              assertTrue(
                sibling == Outcome.Response(200, "ok"),
                client.goAway.isEmpty,
                client.resetsFor(1).isEmpty,
              )
            } finally client.close()
          }
        }
      },
      test("socket EOF mid-body closes the connection without taking the server down") {
        withServer(abortRoutes) { port =>
          ZIO.attemptBlocking {
            val first   = new StreamClient(port)
            try {
              first.sendHeaders("POST", "/abort", streamId = 1, endStream = false, declared = None)
              first.sendData(1, bytes(100)(_ => 0x45.toByte), endStream = false)
            } finally first.close()
            // The server must still accept and serve new connections.
            val second  = new StreamClient(port)
            val outcome =
              try second.get(1, "/ok")
              finally second.close()
            assertTrue(outcome == Outcome.Response(200, "ok"))
          }
        }
      },
      test("request trailers end the body, are dropped, and must carry END_STREAM") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/trailers"),
            handler { (req: Request) =>
              val trailerHeaders =
                req.headers.toList.count(_._1.equalsIgnoreCase("x-checksum"))
              responseAsResult(Response.text(countBytes(req).toString + ":" + trailerHeaders))
            },
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/trailers", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(64)(_ => 0x45.toByte), endStream = false)
              client.sendFrame(
                Headers(
                  streamId = 1,
                  headerBlock = client.encode(List(HeaderField("x-checksum", "abc"))),
                  endStream = true,
                  endHeaders = true,
                ),
              )
              val withTrailers = client.await(1)

              // Trailing HEADERS without END_STREAM is a protocol error.
              client.sendHeaders("POST", "/trailers", streamId = 3, endStream = false, declared = None)
              client.sendData(3, bytes(8)(_ => 0x46.toByte), endStream = false)
              client.sendFrame(
                Headers(
                  streamId = 3,
                  headerBlock = client.encode(List(HeaderField("x-checksum", "abc"))),
                  endStream = false,
                  endHeaders = true,
                ),
              )
              val bad = client.await(3) match {
                case Outcome.Reset(code) => code
                case other               => throw new AssertionError("expected a reset, got " + other)
              }
              assertTrue(
                withTrailers == Outcome.Response(200, "64:0"),
                bad == H2Error.Code.PROTOCOL_ERROR,
              )
            } finally client.close()
          }
        }
      },
      test("the connection stays usable for a second streamed body") {
        withServer(countRoutes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val first  = client.post(
                streamId = 1,
                path = "/count",
                chunks = Seq(bytes(30000)(_ => 0x47.toByte)),
                declared = None,
              )
              val second =
                client.post(streamId = 3, path = "/count", chunks = Seq(bytes(20)(_ => 0x48.toByte)), declared = None)
              assertTrue(
                first == Outcome.Response(200, "30000"),
                second == Outcome.Response(200, "20"),
              )
            } finally client.close()
          }
        }
      },
      test("a route-level limit resets a declared oversized body at the head without draining") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) => responseAsResult(Response.text(countBytes(req).toString)) },
          ).bodyLimit(8L),
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/limited", streamId = 1, endStream = false, declared = Some(20L))
              // The reset is due at the head: no body bytes are needed (and no
              // drain is performed).
              val reset   = client.await(1) match {
                case Outcome.Reset(code) => code
                case other               => throw new AssertionError("expected a reset, got " + other)
              }
              // Trailing DATA the peer already had in flight is dropped and
              // credited on the closed-stream path without hurting the sibling.
              client.sendData(1, bytes(20)(_ => 0x60.toByte), endStream = true)
              val sibling = client.get(3, "/ok")
              assertTrue(reset == H2Error.Code.FLOW_CONTROL_ERROR, sibling == Outcome.Response(200, "ok"))
            } finally client.close()
          }
        }
      },
      test("a route-level limit resets a chunked body at the crossing chunk") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) => responseAsResult(Response.text(countBytes(req).toString)) },
          ).bodyLimit(8L),
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/limited", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(4)(_ => 0x61.toByte), endStream = false)
              client.sendData(1, bytes(4)(_ => 0x62.toByte), endStream = false)
              client.sendData(1, bytes(4)(_ => 0x63.toByte), endStream = false)
              val reset   = client.await(1) match {
                case Outcome.Reset(code) => code
                case other               => throw new AssertionError("expected a reset, got " + other)
              }
              val sibling = client.get(3, "/ok")
              assertTrue(reset == H2Error.Code.FLOW_CONTROL_ERROR, sibling == Outcome.Response(200, "ok"))
            } finally client.close()
          }
        }
      },
      test("a body within the route-level limit is served") {
        val route = Route(
          RoutePattern(Method.POST, "/limited"),
          handler { (req: Request) => responseAsResult(Response.text(countBytes(req).toString)) },
        ).bodyLimit(8L)
        withServer(Routes(route)) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val out =
                client.post(streamId = 1, path = "/limited", chunks = Seq(bytes(8)(_ => 0x64.toByte)), declared = None)
              assertTrue(out == Outcome.Response(200, "8"))
            } finally client.close()
          }
        }
      },
      test("a handler that ignores the body answers first and cancels the upload with NO_ERROR") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/ignore"),
            handler { (_: Request) => responseAsResult(Response.text("ignored")) },
          ),
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/ignore", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(64)(_ => 0x51.toByte), endStream = false)
              val response  = client.await(1)
              val resetSeen = client.pumpUntil(3000)(client.resetsFor(1).contains(H2Error.Code.NO_ERROR))
              val reset     = client.resetsFor(1)
              val sibling   = client.get(3, "/ok")
              assertTrue(
                response == Outcome.Response(200, "ignored"),
                resetSeen,
                reset.contains(H2Error.Code.NO_ERROR),
                sibling == Outcome.Response(200, "ok"),
              )
            } finally client.close()
          }
        }
      },
      test("trailing HEADERS racing a response-first reset is dropped and keeps the connection alive") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/ignore"),
            handler { (_: Request) => responseAsResult(Response.text("ignored")) },
          ),
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/ignore", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(64)(_ => 0x51.toByte), endStream = false)
              val response  = client.await(1)
              // Wait for the server's NO_ERROR reset to reach the wire before
              // the peer's trailing trailer block is sent.
              val resetSeen = client.pumpUntil(3000)(client.resetsFor(1).contains(H2Error.Code.NO_ERROR))
              client.sendFrame(
                Headers(
                  streamId = 1,
                  headerBlock = client.encode(List(HeaderField("x-checksum", "abc"))),
                  endStream = true,
                  endHeaders = true,
                ),
              )
              // A second tolerated trailing block on the same locally-reset
              // stream must also be dropped rather than killing the connection.
              client.sendFrame(
                Headers(
                  streamId = 1,
                  headerBlock = client.encode(List(HeaderField("x-second", "def"))),
                  endStream = true,
                  endHeaders = true,
                ),
              )
              val sibling   = client.get(3, "/ok")
              assertTrue(
                response == Outcome.Response(200, "ignored"),
                resetSeen,
                sibling == Outcome.Response(200, "ok"),
                client.goAway.isEmpty,
              )
            } finally client.close()
          }
        }
      },
      test("returning request.body as the response body streams the upload through") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/forward"),
            handler { (req: Request) => responseAsResult(Response(status = Status.Ok, body = req.body)) },
          ),
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val bodyText = "hello-forward-body"
              val chunks   =
                Seq(
                  Chunk.fromArray(bodyText.substring(0, 6).getBytes(StandardCharsets.UTF_8)),
                  Chunk.fromArray(bodyText.substring(6).getBytes(StandardCharsets.UTF_8)),
                )
              val out      = client.post(streamId = 1, path = "/forward", chunks = chunks, declared = None)
              val sibling  = client.get(3, "/ok")
              assertTrue(
                out == Outcome.Response(200, bodyText),
                client.resetsFor(1).isEmpty,
                sibling == Outcome.Response(200, "ok"),
              )
            } finally client.close()
          }
        }
      },
      test("request-body limit failures surface to the handler as RequestBodyException") {
        val seen   = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
        val caught = new java.util.concurrent.CountDownLatch(1)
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
                  caught.countDown()
                  throw e
              }
            },
          ).bodyLimit(8L),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/limited", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(4)(_ => 0x61.toByte), endStream = false)
              client.sendData(1, bytes(6)(_ => 0x62.toByte), endStream = true)
              val reset      = client.await(1) match {
                case Outcome.Reset(code) => code
                case other               => throw new AssertionError("expected a reset, got " + other)
              }
              val handlerSaw = caught.await(5, TimeUnit.SECONDS)
              val error      = seen.get()
              assertTrue(
                handlerSaw,
                reset == H2Error.Code.FLOW_CONTROL_ERROR,
                error.isInstanceOf[RequestBodyException.TooLarge],
              )
            } finally client.close()
          }
        }
      },
      test("a declared content-length is reported uniformly and an unknown length reports absent") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/declared"),
            handler { (req: Request) =>
              responseAsResult(Response.text(bodyLength(req) + ":" + req.body.toChunk.length))
            },
          ),
          Route(
            RoutePattern(Method.POST, "/unknown"),
            handler { (req: Request) =>
              responseAsResult(Response.text(bodyLength(req) + ":" + req.body.toChunk.length))
            },
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val body     = bytes(12)(_ => 0x49.toByte)
              val declared = client.post(1, "/declared", Seq(body), declared = Some(12L))
              val unknown  = client.post(3, "/unknown", Seq(body), declared = None)
              assertTrue(
                declared == Outcome.Response(200, "12:12"),
                unknown == Outcome.Response(200, "unknown:12"),
              )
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
        withServer(routes, maxPrefetched = Connector.DefaultPrefetchThresholdBytes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/prefetched", streamId = 1, endStream = false, declared = Some(12L))
              client.sendData(1, bytes(6)(_ => 0x4a.toByte), endStream = false)
              val dispatchedEarly = handlerStarted.await(500, TimeUnit.MILLISECONDS)
              client.sendData(1, bytes(6)(_ => 0x4b.toByte), endStream = true)
              val response        = client.await(1)
              assertTrue(
                !dispatchedEarly,
                response == Outcome.Response(200, "12:12"),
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
        withServer(routes, maxPrefetched = 8L) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/streamed", streamId = 1, endStream = false, declared = Some(16L))
              client.sendData(1, bytes(1)(_ => 0x4c.toByte), endStream = false)
              val sawFirst = firstSeen.await(5, TimeUnit.SECONDS)
              client.sendData(1, bytes(15)(_ => 0x4d.toByte), endStream = true)
              val response = client.await(1)
              assertTrue(sawFirst, response == Outcome.Response(200, "16"))
            } finally client.close()
          }
        }
      },
      test("prefetchThresholdBytes = 0 streams a small declared body live") {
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
        withServer(routes, maxPrefetched = 0L) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/streamed", streamId = 1, endStream = false, declared = Some(8L))
              client.sendData(1, bytes(4)(_ => 0x61.toByte), endStream = false)
              val sawFirst = firstSeen.await(5, TimeUnit.SECONDS)
              client.sendData(1, bytes(4)(_ => 0x62.toByte), endStream = true)
              val response = client.await(1)
              assertTrue(sawFirst, response == Outcome.Response(200, "8"))
            } finally client.close()
          }
        }
      },
      test("a Content-Length: 0 body reports length 0 and yields no bytes") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/zero"),
            handler { (req: Request) =>
              responseAsResult(Response.text(bodyLength(req) + ":" + countBytes(req)))
            },
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val response = client.post(streamId = 1, path = "/zero", chunks = Seq.empty, declared = Some(0L))
              assertTrue(response == Outcome.Response(200, "0:0"))
            } finally client.close()
          }
        }
      },
      test("a prefetched request body is one-shot: a second read sees the end") {
        withServer(twiceRoutes, maxPrefetched = 4096L) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val response =
                client
                  .post(streamId = 1, path = "/twice", chunks = Seq(bytes(8)(_ => 0x61.toByte)), declared = Some(8L))
              assertTrue(response == Outcome.Response(200, "8:0"))
            } finally client.close()
          }
        }
      },
      test("a streamed declared request body is one-shot: a second read sees the end") {
        withServer(twiceRoutes, maxPrefetched = 0L) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val response =
                client
                  .post(streamId = 1, path = "/twice", chunks = Seq(bytes(8)(_ => 0x61.toByte)), declared = Some(8L))
              assertTrue(response == Outcome.Response(200, "8:0"))
            } finally client.close()
          }
        }
      },
      test("a chunked request body is one-shot: a second read sees the end") {
        withServer(twiceRoutes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val response =
                client.post(streamId = 1, path = "/twice", chunks = Seq(bytes(8)(_ => 0x61.toByte)), declared = None)
              assertTrue(response == Outcome.Response(200, "8:0"))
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
            handler { (req: Request) => responseAsResult(Response(status = Status.Ok, body = req.body)) },
          ),
        ) @@ zio.http.Middleware.requestDump(logger = s => requestLogs.add(s), includeBody = true) @@
          zio.http.Middleware.responseDump(logger = s => responseLogs.add(s), includeBody = true)
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val chunks     =
                Seq(
                  Chunk.fromArray("hello".getBytes(StandardCharsets.UTF_8)),
                  Chunk.fromArray(" world".getBytes(StandardCharsets.UTF_8)),
                )
              val response   = client.post(streamId = 1, path = "/echo", chunks = chunks, declared = None)
              val reqLogged  = requestLogs.toArray.exists(_.toString.contains("hello world"))
              val respLogged = responseLogs.toArray.exists(_.toString.contains("hello world"))
              assertTrue(
                response == Outcome.Response(200, "hello world"),
                reqLogged,
                respLogged,
              )
            } finally client.close()
          }
        }
      },
      test("partial-read forwarding frames the claimed request stream as empty and cancels the tail") {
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
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes, maxPrefetched = 0L) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/partial-forward", streamId = 1, endStream = false, declared = Some(8L))
              client.sendData(1, bytes(4)(_ => 0x61.toByte), endStream = false)
              val response  = client.await(1)
              val resetSeen =
                client.pumpUntil(3000)(client.resetsFor(1).contains(H2Error.Code.NO_ERROR))
              // The cancelled tail is dropped if it still arrives.
              client.sendData(1, bytes(4)(_ => 0x62.toByte), endStream = true)
              val sibling   = client.get(3, "/ok")
              assertTrue(
                response == Outcome.Response(200, ""),
                client.headersFor(1).forall(_.name != "content-length"),
                resetSeen,
                client.resetsFor(1).contains(H2Error.Code.NO_ERROR),
                sibling == Outcome.Response(200, "ok"),
              )
            } finally client.close()
          }
        }
      },
      test("a declared-length mismatch surfaces to the handler as RequestBodyException.Malformed") {
        val seen   = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
        val caught = new CountDownLatch(1)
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
                  caught.countDown()
                  throw e
              }
            },
          ),
        )
        withServer(routes, maxPrefetched = 0L) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/malformed", streamId = 1, endStream = false, declared = Some(8L))
              client.sendData(1, bytes(4)(_ => 0x61.toByte), endStream = true)
              val reset      = client.await(1) match {
                case Outcome.Reset(code) => code
                case other               => throw new AssertionError("expected a reset, got " + other)
              }
              val handlerSaw = caught.await(5, TimeUnit.SECONDS)
              val error      = seen.get()
              assertTrue(
                handlerSaw,
                reset == H2Error.Code.PROTOCOL_ERROR,
                error != null,
                error.isInstanceOf[RequestBodyException.Malformed],
              )
            } finally client.close()
          }
        }
      },
      test("socket EOF while the handler reads surfaces RequestBodyException.Aborted") {
        val seen   = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
        val caught = new CountDownLatch(1)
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
                  caught.countDown()
                  throw e
              }
            },
          ),
        )
        withServer(routes, maxPrefetched = 0L) { port =>
          ZIO.attemptBlocking {
            val client     = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/abort", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(3)(_ => 0x61.toByte), endStream = false)
            } finally client.close()
            val handlerSaw = caught.await(5, TimeUnit.SECONDS)
            val error      = seen.get()
            assertTrue(handlerSaw, error != null, error.isInstanceOf[RequestBodyException.Aborted])
          }
        }
      },
      test("oversized request trailers reset with ENHANCE_YOUR_CALM") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/trailers"),
            handler { (req: Request) => responseAsResult(Response.text(countBytes(req).toString)) },
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/trailers", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(8)(_ => 0x45.toByte), endStream = false)
              client.sendFrame(
                Headers(
                  streamId = 1,
                  headerBlock = client.encode(List(HeaderField("x-giant", "x" * 9000))),
                  endStream = true,
                  endHeaders = true,
                ),
              )
              val outcome = client.await(1)
              assertTrue(outcome == Outcome.Reset(H2Error.Code.ENHANCE_YOUR_CALM))
            } finally client.close()
          }
        }
      },
      test("forbidden request trailer fields reset with PROTOCOL_ERROR") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/trailers"),
            handler { (req: Request) => responseAsResult(Response.text(countBytes(req).toString)) },
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/trailers", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(8)(_ => 0x45.toByte), endStream = false)
              client.sendFrame(
                Headers(
                  streamId = 1,
                  headerBlock = client.encode(List(HeaderField(":method", "GET"))),
                  endStream = true,
                  endHeaders = true,
                ),
              )
              val outcome = client.await(1)
              assertTrue(outcome == Outcome.Reset(H2Error.Code.PROTOCOL_ERROR))
            } finally client.close()
          }
        }
      },
      test("prefetch readAll batches connection credit and emits no stream credit after terminal") {
        val flow            = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)
        flow.markBuffered(1)
        val frames          = Vector(
          Data(1, bytes(10000)(_ => 0x41.toByte), endStream = false),
          Data(1, bytes(10000)(_ => 0x42.toByte), endStream = false),
          Data(1, bytes(10000)(_ => 0x43.toByte), endStream = false),
          Data(1, bytes(10000)(_ => 0x44.toByte), endStream = true),
        )
        frames.foreach { frame =>
          flow.onDataReceived(1, FlowController.paddedLength(frame))
          flow.onStreamingDelivery(1, FlowController.paddedLength(frame))
        }
        val connectionEmits = mutable.ListBuffer.empty[Int]
        val streamEmits     = mutable.ListBuffer.empty[Int]
        var pullIndex       = 0
        var pollIndex       = 1
        val reader          =
          new H2RequestBody(
            streamId = 1,
            declaredLength = Long.MinValue,
            maxBytes = 100000L,
            flowController = flow,
            pullFrame = () => {
              val frame = frames(pullIndex)
              pullIndex += 1
              frame
            },
            pollNext = () => {
              if (pollIndex < frames.length) {
                val frame = frames(pollIndex)
                pollIndex += 1
                frame
              } else MuxEmpty
            },
            reset = _ => (),
            emitCredit = allowStreamCredit => {
              if (allowStreamCredit) {
                val streamIncrement = flow.takeStreamCredit(1)
                if (streamIncrement > 0) streamEmits += streamIncrement
              }
              val connectionIncrement = flow.takeConnectionCredit()
              if (connectionIncrement > 0) connectionEmits += connectionIncrement
            },
            onBodyEnd = () => (),
          )
        val chunk           = reader.readAll()
        val removed         = flow.removeStream(1)
        assertTrue(
          chunk.length == 40000,
          connectionEmits.toList == List(40000),
          streamEmits.isEmpty,
          removed == 0,
          flow.pendingStreamCreditBytes(1) == 0L,
        )
      },
      test("prefetch readAll rejects a crossing frame before retaining it") {
        val flow    = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)
        flow.markBuffered(1)
        val frames  = Array(
          Data(1, bytes(20000)(_ => 0x41.toByte), endStream = false),
          Data(1, bytes(20000)(_ => 0x42.toByte), endStream = true),
        )
        frames.foreach { frame =>
          flow.onDataReceived(1, FlowController.paddedLength(frame))
          flow.onStreamingDelivery(1, FlowController.paddedLength(frame))
        }
        val resets  = mutable.ListBuffer.empty[H2Error.Code]
        var index   = 0
        val reader  =
          new H2RequestBody(
            streamId = 1,
            declaredLength = Long.MinValue,
            maxBytes = 30000L,
            flowController = flow,
            pullFrame = () => {
              val frame = frames(index)
              index += 1
              frame
            },
            pollNext = () => {
              if (index < frames.length) {
                val frame = frames(index)
                index += 1
                frame
              } else MuxEmpty
            },
            reset = code => resets += code,
            emitCredit = _ => (),
            onBodyEnd = () => (),
          )
        val failure =
          try {
            reader.readAll()
            null
          } catch { case error: Throwable => error }
        assertTrue(
          failure != null,
          failure.isInstanceOf[RequestBodyException.TooLarge],
          resets.toList == List(H2Error.Code.FLOW_CONTROL_ERROR),
          index == 2,
        )
      },
      test("prefetch readAll reassembles a 4 MiB body across 256 DATA frames") {
        withServer(
          digestRoutes,
          maxBody = 8L * 1024L * 1024L,
          maxPrefetched = 4L * 1024L * 1024L,
        ) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val body     = Array.tabulate(4 * 1024 * 1024) { i => (i % 251).toByte }
              var sum      = 0L
              var index    = 0
              while (index < body.length) {
                sum = (sum * 31L + (body(index).toInt & 0xff)) & 0x7fffffffL
                index += 1
              }
              val response = client.postWindowed(
                streamId = 1,
                path = "/digest",
                body = body,
                declared = Some(body.length.toLong),
                frameBytes = 16384,
              )
              assertTrue(
                response == Outcome.Response(200, s"${body.length}:$sum"),
                client.windowUpdatesFor(1).nonEmpty,
              )
            } finally client.close()
          }
        }
      },
      test("prefetch readAll allocation grows with body size, not frame count squared") {
        ZIO.attemptBlocking {
          val bean  = java.lang.management.ManagementFactory.getThreadMXBean
            .asInstanceOf[com.sun.management.ThreadMXBean]
          val frame = 16384

          def measure(frameCount: Int): (Int, Long) = {
            val total     = frameCount * frame
            val frames    = Array.tabulate(frameCount) { i =>
              val data = new Array[Byte](frame)
              java.util.Arrays.fill(data, (i % 251).toByte)
              Data(1, Chunk.fromArray(data), endStream = i == frameCount - 1)
            }
            val flow      = new FlowController(total, total)
            flow.registerStream(1)
            flow.markBuffered(1)
            var pullIndex = 0
            var pollIndex = 1
            val reader    =
              new H2RequestBody(
                streamId = 1,
                declaredLength = total.toLong,
                maxBytes = total.toLong,
                flowController = flow,
                pullFrame = () => {
                  val next = frames(pullIndex)
                  pullIndex += 1
                  next
                },
                pollNext = () => {
                  if (pollIndex < frames.length) {
                    val next = frames(pollIndex)
                    pollIndex += 1
                    next
                  } else MuxEmpty
                },
                reset = _ => (),
                emitCredit = _ => (),
                onBodyEnd = () => (),
              )
            val before    = bean.getCurrentThreadAllocatedBytes
            val chunk     = reader.readAll()
            val allocated = bean.getCurrentThreadAllocatedBytes - before
            var valid     = chunk.length == total
            var index     = 0
            var offset    = 0
            while (valid && index < frameCount) {
              val expected = (index % 251).toByte
              valid = chunk(offset) == expected && chunk(offset + frame - 1) == expected
              index += 1
              offset += frame
            }
            (if (valid) chunk.length else -1, allocated)
          }

          measure(64) // warm the readAll loop before measuring
          val (smallBytes, smallAllocated) = measure(64)  // 1 MiB / 64 frames
          val (largeBytes, largeAllocated) = measure(256) // 4 MiB / 256 frames
          val ratio                        = largeAllocated.toDouble / math.max(1.0, smallAllocated.toDouble)
          println(
            s"prefetch readAll allocation: small=$smallAllocated bytes ($smallBytes B / 64 frames), " +
              s"large=$largeAllocated bytes ($largeBytes B / 256 frames), ratio=$ratio",
          )
          assertTrue(
            smallBytes == 64 * frame,
            largeBytes == 256 * frame,
            // The old builder copied the accumulated bytes on every frame
            // (~537 MiB for 4 MiB / 256 frames); a linear accumulator stays
            // within a small multiple of the body.
            largeAllocated < 32L * 1024L * 1024L,
            ratio < 8.0,
          )
        }
      },
    ) @@ sequential

  // ── routes ───────────────────────────────────────────────────────────────

  private def countRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/count"),
        handler { (req: Request) =>
          responseAsResult(Response.text(countBytes(req).toString))
        },
      ),
    )

  private def digestRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/digest"),
        handler { (req: Request) =>
          var sum   = 0L
          var count = 0L
          req.body.toStream.runForeach { byte =>
            sum = (sum * 31L + (byte.toInt & 0xff)) & 0x7fffffffL
            count += 1L
          } match {
            case Right(_)         => responseAsResult(Response.text(s"$count:$sum"))
            case Left(impossible) => throw impossible
          }
        },
      ),
    )

  private def twiceRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/twice"),
        handler { (req: Request) =>
          val first  = req.body.toChunk
          val second = req.body.toChunk
          responseAsResult(Response.text(s"${first.length}:${second.length}"))
        },
      ),
    )

  private def abortRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/abort"),
        handler { (req: Request) =>
          // The pull fails on the peer's RST/EOF; the defect is mapped by the
          // engine and the stream is already gone.
          countBytes(req)
          responseAsResult(Response.text("unreachable"))
        },
      ),
      Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
    )

  private def countBytes(req: Request): Long = {
    var total = 0L
    req.body.toStream.runForeach { _ => total += 1L } match {
      case Right(_)         => total
      case Left(impossible) => throw impossible
    }
  }

  /** `Body.length` is a zio-blocks `Maybe`; render its `Option` shape. */
  private def bodyLength(req: Request): String =
    req.body.length.toOption.map(_.toString).getOrElse("unknown")

  private def bytes(n: Int)(f: Int => Byte): Chunk[Byte] =
    Chunk.fromArray(Array.tabulate(n)(f))

  private def withServer[R](
    routes: Routes[Any],
    maxBody: Long = Connector.DefaultMaxRequestBodySize,
    maxPrefetched: Long = 0L,
  )(use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt {
          val connector =
            Connector(
              bind = BindAddress.localhost(0),
              maxRequestBodySize = maxBody,
              prefetchThresholdBytes = maxPrefetched,
            )
          LoomServer(connector).serve(routes, Context.empty)
        },
      )(handle => ZIO.attemptBlocking(handle.shutdownAndWait()).ignore)
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, value) => value
          case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
        }
        use(port)
      }

  // ── raw client ───────────────────────────────────────────────────────────

  private sealed trait Outcome
  private object Outcome {
    final case class Response(status: Int, bodyText: String) extends Outcome
    final case class Reset(code: H2Error.Code)               extends Outcome
  }

  private sealed trait Event
  private object Event {
    final case class Headers(fields: List[HeaderField], endStream: Boolean) extends Event
    final case class Data(data: Chunk[Byte], endStream: Boolean)            extends Event
    final case class Reset(code: H2Error.Code)                              extends Event
    final case class GoAway(code: H2Error.Code)                             extends Event
  }

  /**
   * Minimal raw HTTP/2 client with an explicit pump, so a test can interleave
   * two streams on one connection and inspect WINDOW_UPDATE frames while a
   * handler is paused.
   */
  private final class StreamClient(port: Int) extends H2RawClientFixture.RawWireH2Client(port, 15000) {
    private val events         = mutable.Map.empty[Int, mutable.Queue[Event]]
    private val windows        = mutable.ListBuffer.empty[(Int, Int)]
    private val resets         = mutable.ListBuffer.empty[(Int, H2Error.Code)]
    private val headersSeen    = mutable.Map.empty[Int, List[HeaderField]]
    private var goAwayFrame    = Option.empty[(Int, H2Error.Code)]
    private var serverSettings = Map.empty[Int, Long]

    override protected def onServerSettings(values: List[Setting]): Unit =
      serverSettings = values.map(setting => setting.id -> setting.value).toMap

    handshake()

    def encode(fields: List[HeaderField]): Chunk[Byte] = encoder.encode(fields)

    def sendHeaders(
      method: String,
      path: String,
      streamId: Int,
      endStream: Boolean,
      declared: Option[Long],
    ): Unit = {
      val base   = List(
        HeaderField(":method", method),
        HeaderField(":path", path),
        HeaderField(":scheme", "http"),
        HeaderField(":authority", s"127.0.0.1:$port"),
      )
      val fields = declared.fold(base)(length => base :+ HeaderField("content-length", length.toString))
      sendFrame(Headers(streamId, encoder.encode(fields), endStream, endHeaders = true))
    }

    def sendData(streamId: Int, data: Chunk[Byte], endStream: Boolean): Unit =
      sendFrame(Data(streamId, data, endStream))

    def resetsFor(streamId: Int): Option[H2Error.Code] =
      resets.collectFirst { case (id, code) if id == streamId => code }

    def headersFor(streamId: Int): List[HeaderField] =
      headersSeen.getOrElse(streamId, Nil)

    def windowUpdatesFor(streamId: Int): List[Int] =
      windows.toList.collect { case (id, increment) if id == streamId => increment }

    def goAway: Option[(Int, H2Error.Code)] = goAwayFrame

    def post(
      streamId: Int,
      path: String,
      chunks: Seq[Chunk[Byte]],
      declared: Option[Long],
    ): Outcome = {
      sendHeaders("POST", path, streamId, endStream = chunks.isEmpty, declared)
      var index = 0
      while (index < chunks.length) {
        sendData(streamId, chunks(index), endStream = index == chunks.length - 1)
        index += 1
      }
      await(streamId)
    }

    /**
     * Uploads a large body while honouring the server's connection and
     * per-stream send windows: stops sending when either runs out, reads frames
     * (recording WINDOW_UPDATEs and queueing response events) until credit
     * arrives, and resumes. Needed for bodies larger than the 64 KiB initial
     * window, such as the raised-prefetch-threshold regression.
     */
    def postWindowed(
      streamId: Int,
      path: String,
      body: Array[Byte],
      declared: Option[Long],
      frameBytes: Int,
    ): Outcome = {
      sendHeaders("POST", path, streamId, endStream = body.isEmpty, declared)
      val initialWindow    = serverSettings.getOrElse(
        Setting.INITIAL_WINDOW_SIZE,
        H2Settings.DefaultInitialWindowSize,
      )
      val maxFrame         = math
        .min(
          frameBytes.toLong,
          serverSettings.getOrElse(Setting.MAX_FRAME_SIZE, H2Settings.DefaultMaxFrameSize),
        )
      var connectionWindow = H2Settings.DefaultInitialWindowSize
      var streamWindow     = initialWindow
      var offset           = 0
      while (offset < body.length) {
        val available = math.min(math.min(connectionWindow, streamWindow), maxFrame).toInt
        if (available <= 0) {
          readFrame() match {
            case WindowUpdate(0, increment)                    =>
              windows += ((0, increment))
              connectionWindow += increment.toLong
            case WindowUpdate(id, increment) if id == streamId =>
              windows += ((id, increment))
              streamWindow += increment.toLong
            case rst: RstStream                                =>
              handle(rst)
              return await(streamId)
            case other                                         =>
              handle(other)
          }
        } else {
          val end       = math.min(offset + available, body.length)
          val endStream = end == body.length
          sendData(streamId, Chunk.fromArray(java.util.Arrays.copyOfRange(body, offset, end)), endStream)
          connectionWindow -= (end - offset).toLong
          streamWindow -= (end - offset).toLong
          offset = end
        }
      }
      await(streamId)
    }

    def get(streamId: Int, path: String): Outcome = {
      sendHeaders("GET", path, streamId, endStream = true, declared = None)
      await(streamId)
    }

    def await(streamId: Int, timeoutMs: Long = 10000L): Outcome = {
      val previous = socket.getSoTimeout
      socket.setSoTimeout(timeoutMs.toInt)
      val headers  = mutable.ListBuffer.empty[HeaderField]
      var body     = Chunk.empty[Byte]
      var done     = false
      var result   = Option.empty[Outcome]
      try {
        while (!done && result.isEmpty) {
          nextEvent(streamId) match {
            case Event.Headers(fields, end) =>
              headers ++= fields
              done = end
            case Event.Data(data, end)      =>
              body = body ++ data
              done = end
            case Event.Reset(code)          => result = Some(Outcome.Reset(code))
            case Event.GoAway(code)         =>
              throw new AssertionError("Connection failed with GOAWAY: " + code)
          }
        }
      } finally socket.setSoTimeout(previous)

      result.getOrElse {
        val decodedHeaders = headers.toList
        headersSeen(streamId) = decodedHeaders
        val status         = decodedHeaders
          .find(_.name == ":status")
          .map(_.value.toInt)
          .getOrElse(throw new AssertionError("Missing :status"))
        Outcome.Response(status, new String(body.toArray, StandardCharsets.UTF_8))
      }
    }

    /**
     * Reads frames until `done` becomes true or `timeoutMs` elapses, updating
     * the client's window/reset/header bookkeeping via [[handle]]. Returns
     * whether the condition was observed. Bounded and event-driven: no fixed
     * sleep is used to wait for a frame.
     */
    def pumpUntil(timeoutMs: Int)(done: => Boolean): Boolean = {
      val previous = socket.getSoTimeout
      val deadline = java.lang.System.currentTimeMillis() + timeoutMs.toLong
      try {
        var satisfied = done
        while (!satisfied && java.lang.System.currentTimeMillis() < deadline) {
          val remaining = math.max(1L, deadline - java.lang.System.currentTimeMillis()).min(25L).toInt
          socket.setSoTimeout(remaining)
          try handle(readFrame())
          catch { case _: SocketTimeoutException => () }
          satisfied = done
        }
        satisfied
      } finally socket.setSoTimeout(previous)
    }

    private def nextEvent(streamId: Int): Event = {
      val buffered = events.get(streamId)
      if (buffered.exists(_.nonEmpty)) return buffered.get.dequeue()
      while (true) {
        handle(readFrame())
        val queue = events.get(streamId)
        if (queue.exists(_.nonEmpty)) return queue.get.dequeue()
      }
      throw new AssertionError("unreachable")
    }

    private def handle(frame: H2Frame): Unit =
      frame match {
        case Settings(false, _)                     => sendFrame(Settings(ack = true, Nil))
        case Settings(true, _)                      => ()
        case WindowUpdate(streamId, increment)      => windows += ((streamId, increment))
        case rst: RstStream                         =>
          resets += ((rst.streamId, rst.errorCode))
          enqueue(rst.streamId, Event.Reset(rst.errorCode))
        case GoAway(lastStreamId, code, _)          =>
          goAwayFrame = Some((lastStreamId, code))
        case Headers(streamId, block, end, _, _, _) =>
          val fields = decoder.decode(block) match {
            case Right(decoded) => decoded
            case Left(error)    => throw new AssertionError("HPACK decode: " + error)
          }
          enqueue(streamId, Event.Headers(fields, end))
        case Data(streamId, data, end, _)           =>
          enqueue(streamId, Event.Data(data, end))
        case _                                      => ()
      }

    private def enqueue(streamId: Int, event: Event): Unit =
      events.getOrElseUpdate(streamId, mutable.Queue.empty).enqueue(event)
  }
}
