package zio.http.h2

import java.io.EOFException
import java.net.{Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.collection.mutable

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.body.{BodyResult, HasBody, TypedRequest}
import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, HpackDecoder, HpackEncoder}
import zio.http.{
  BindAddress,
  BoundAddress,
  Connector,
  Handler,
  LoomServer,
  Method,
  Request,
  Response,
  Route,
  Routes,
  Status,
  handler,
}

/**
 * Streaming H2 request bodies over a real loopback server: a route opted in
 * with `Route#streamBody` must hand the handler bytes while the peer is still
 * sending, keep receive memory bounded by the flow-control window, keep
 * siblings alive, and preserve the buffered path's reset codes.
 */
object H2StreamingRequestBodySpec extends ZIOSpecDefault {

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2StreamingRequestBodySpec")(
      test("chunk boundaries do not change the bytes or the length the handler sees") {
        withServer(countRoutes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val body   = bytes(16000) { i => (i % 251).toByte }
              val single =
                client.post(streamId = 1, path = "/count", chunks = Seq(body), declared = Some(body.length.toLong))
              val split  =
                client.post(
                  streamId = 3,
                  path = "/count",
                  chunks = body.toArray.grouped(37).map(a => Chunk.fromArray(a)).toSeq,
                  declared = None,
                )
              assertTrue(
                single == Outcome.Response(200, "16000"),
                split == Outcome.Response(200, "16000"),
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
          ).streamBody,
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
        val routes      = Routes(
          Route(
            RoutePattern(Method.POST, "/slow"),
            handler { (req: Request) =>
              slowStarted.countDown()
              // Longer than the client's pause window: nothing is pulled while
              // the sibling runs.
              Thread.sleep(500L)
              responseAsResult(Response.text(countBytes(req).toString))
            },
          ).streamBody,
          Route(
            RoutePattern(Method.POST, "/sibling"),
            handler { (req: Request) =>
              responseAsResult(Response.text(countBytes(req).toString))
            },
          ).streamBody,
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
              // While the handler sleeps, the server must credit the connection
              // window (queued bytes) but must not credit the stream window
              // (nothing has been pulled).
              client.pumpFor(150)
              val connectionCredit = client.windowUpdatesFor(0).sum
              val streamCredit     = client.windowUpdatesFor(1).sum
              // A sibling stream with its own small body completes during the
              // pause: the slow consumer did not stall the connection.
              client.sendHeaders("POST", "/sibling", streamId = 3, endStream = false, declared = Some(4L))
              client.sendData(3, Chunk.fromArray(Array[Byte](7, 7, 7, 7)), endStream = true)
              val sibling          = client.await(3, timeoutMs = 3000)
              // Finish the slow body; the handler wakes and pulls it.
              client.sendData(1, Chunk.fromArray(chunk.toArray.take(12000)), endStream = true)
              val slow             = client.await(1, timeoutMs = 10000)
              assertTrue(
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
              assertTrue(sibling == Outcome.Response(200, "ok"), client.goAway.isEmpty)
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
          ).streamBody,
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
      test("a route-level limit resets a declared oversized body before the handler") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) => responseAsResult(Response.text(countBytes(req).toString)) },
          ).streamBody(8L),
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/limited", streamId = 1, endStream = false, declared = Some(20L))
              // The declared-over-cap path drains the wire before resetting, so
              // the peer must send the body it announced.
              client.sendData(1, bytes(20)(_ => 0x60.toByte), endStream = true)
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
      test("a route-level limit resets a chunked body at the crossing chunk") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) => responseAsResult(Response.text(countBytes(req).toString)) },
          ).streamBody(8L),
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
        ).streamBody(8L)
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
          ).streamBody,
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/ignore", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(64)(_ => 0x51.toByte), endStream = false)
              val response = client.await(1)
              client.pumpFor(1000)
              val reset    = client.resetsFor(1)
              val sibling  = client.get(3, "/ok")
              assertTrue(
                response == Outcome.Response(200, "ignored"),
                reset.contains(H2Error.Code.NO_ERROR),
                sibling == Outcome.Response(200, "ok"),
              )
            } finally client.close()
          }
        }
      },
      test("a typed discard answers first and cancels the upload with NO_ERROR") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/refuse"),
            handler((req: TypedRequest[HasBody]) => req.discard(Response.text(Status.BadRequest, "refused"))),
          ).streamBody,
          Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok"))),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              client.sendHeaders("POST", "/refuse", streamId = 1, endStream = false, declared = None)
              client.sendData(1, bytes(32)(_ => 0x52.toByte), endStream = false)
              val response = client.await(1)
              client.pumpFor(1000)
              val reset    = client.resetsFor(1)
              val sibling  = client.get(3, "/ok")
              assertTrue(
                response == Outcome.Response(400, "refused"),
                reset.contains(H2Error.Code.NO_ERROR),
                sibling == Outcome.Response(200, "ok"),
              )
            } finally client.close()
          }
        }
      },
      test("a typed HasBody handler reads the live body through the engine source") {
        val typedHandler: TypedRequest[HasBody] => BodyResult =
          req => {
            val (drained, bytes) = req.cursor.readAll()
            drained.respond(Response.text(Status.Ok, bytes.length.toString))
          }
        val routes                                            = Routes(
          Route(RoutePattern(Method.POST, "/typed"), handler(typedHandler)).streamBody,
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val body = bytes(7000)(i => (i % 200).toByte)
              val out  = client.post(streamId = 1, path = "/typed", chunks = Seq(body), declared = None)
              assertTrue(out == Outcome.Response(200, "7000"))
            } finally client.close()
          }
        }
      },
      test("Buffer keeps a materialized body while Stream reports an unknown length") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/buffered"),
            handler { (req: Request) =>
              responseAsResult(Response.text(bodyLength(req) + ":" + req.body.toChunk.length))
            },
          ),
          Route(
            RoutePattern(Method.POST, "/stream"),
            handler { (req: Request) =>
              responseAsResult(Response.text(bodyLength(req) + ":" + req.body.toChunk.length))
            },
          ).streamBody,
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new StreamClient(port)
            try {
              val body     = bytes(12)(_ => 0x49.toByte)
              val buffered = client.post(1, "/buffered", Seq(body), declared = Some(12L))
              val streamed = client.post(3, "/stream", Seq(body), declared = Some(12L))
              assertTrue(
                buffered == Outcome.Response(200, "12:12"),
                streamed == Outcome.Response(200, "unknown:12"),
              )
            } finally client.close()
          }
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
      ).streamBody,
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
      ).streamBody,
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
  )(use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt {
          val connector = Connector(bind = BindAddress.localhost(0), maxRequestBodySize = maxBody)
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
  private final class StreamClient(val port: Int) extends AutoCloseable {
    private val PrefaceBytes =
      "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

    private val socket      = new Socket("127.0.0.1", port)
    socket.setSoTimeout(15000)
    private val out         = socket.getOutputStream
    private val in          = socket.getInputStream
    private var buf         = Chunk.empty[Byte]
    private val encoder     = new HpackEncoder()
    private val decoder     = new HpackDecoder()
    private val events      = mutable.Map.empty[Int, mutable.Queue[Event]]
    private val windows     = mutable.ListBuffer.empty[(Int, Int)]
    private val resets      = mutable.ListBuffer.empty[(Int, H2Error.Code)]
    private var goAwayFrame = Option.empty[(Int, H2Error.Code)]

    handshake()

    def encode(fields: List[HeaderField]): Chunk[Byte] = encoder.encode(fields)

    def sendFrame(frame: H2Frame): Unit = {
      out.write(FrameCodec.encode(frame).toArray)
      out.flush()
    }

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
        val status = headers
          .find(_.name == ":status")
          .map(_.value.toInt)
          .getOrElse(throw new AssertionError("Missing :status"))
        Outcome.Response(status, new String(body.toArray, StandardCharsets.UTF_8))
      }
    }

    /**
     * Reads frames for at most `millis`, recording WINDOW_UPDATE/RST frames.
     */
    def pumpFor(millis: Int): Unit = {
      val previous = socket.getSoTimeout
      socket.setSoTimeout(millis)
      try {
        var running = true
        while (running) {
          try handle(readFrame())
          catch { case _: SocketTimeoutException => running = false }
        }
      } finally socket.setSoTimeout(previous)
    }

    override def close(): Unit =
      try socket.close()
      catch { case _: java.io.IOException => () }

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

    private def readFrame(): H2Frame = {
      while (true) {
        FrameCodec.decode(buf) match {
          case Right((frame, rest))           =>
            buf = rest
            return frame
          case Left(H2Error.InsufficientData) =>
            val tmp  = new Array[Byte](16384)
            val read = in.read(tmp)
            if (read < 0) throw new EOFException("Connection closed")
            buf = buf ++ Chunk.fromArray(java.util.Arrays.copyOf(tmp, read))
          case Left(error)                    =>
            throw new AssertionError("Frame decode error: " + error)
        }
      }
      throw new AssertionError("unreachable")
    }

    private def handshake(): Unit = {
      out.write(PrefaceBytes)
      out.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
      out.flush()
      var done = false
      while (!done) {
        readFrame() match {
          case Settings(false, _) => sendFrame(Settings(ack = true, Nil))
          case Settings(true, _)  => done = true
          case _                  => ()
        }
      }
    }
  }
}
