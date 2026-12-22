package zio.http.h2

import java.io.EOFException
import java.net.SocketTimeoutException

import scala.collection.mutable

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h2.H2Frame._
import zio.http.h2.hpack.HeaderField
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
 * The peer's SETTINGS_INITIAL_WINDOW_SIZE bounds the DATA frames the server may
 * send on a stream (RFC 9113 section 6.5.2). Before this was applied the server
 * used its own configured window as the send initial window and kept sending
 * maxFrameSize frames at a peer that had advertised a smaller window.
 */
object H2PeerInitialWindowSpec extends ZIOSpecDefault {

  private val BodySize = 8192
  private val Payload  = "0123456789abcdef" * (BodySize / 16)

  private val routes: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.GET, "/bytes"),
        handler { (_: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(Payload)))
        },
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2PeerInitialWindowSpec")(
      test("frames are capped by the peer's small INITIAL_WINDOW_SIZE and the body is intact") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new SettingsClient(port, 1024L)
            try {
              client.negotiate()
              client.request("/bytes", 1)
              val result = client.readResponse(1)
              assertTrue(
                result.frames.nonEmpty,
                result.frames.forall(_ <= 1024),
                result.body == Payload,
              )
            } finally client.close()
          }
        }
      },
      test("raising INITIAL_WINDOW_SIZE mid-stream lets a parked sender continue with larger frames") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new SettingsClient(port, 1024L)
            try {
              client.negotiate()
              client.request("/bytes", 1)
              // The first 1024-byte frame fills the advertised stream window.
              val first  = client.readNextData(1)
              client.updateWindow(8192L)
              val result = client.readRemaining(1)
              assertTrue(
                first == 1024,
                result.frames.headOption.contains(1024),
                result.frames.size >= 2,
                result.frames.forall(_ <= 8192),
                result.frames.exists(_ > 1024),
                result.frames.sum == BodySize,
                result.body == Payload,
              )
            } finally client.close()
          }
        }
      },
      test("a zero initial window parks the sender until a SETTINGS update opens it") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new SettingsClient(port, 0L)
            try {
              client.negotiate()
              client.request("/bytes", 1)
              client.readHeaders(1)
              val parked = client.noDataWithin(200)
              client.updateWindow(2048L)
              val result = client.readRemaining(1, replenish = true)
              assertTrue(
                parked,
                result.frames.nonEmpty,
                result.frames.forall(_ <= 2048),
                result.body == Payload,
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
              new H2Transport(routes, Context.empty, Connector(bind = BindAddress.localhost(0)), DefectHandler.default)
                .start(),
            ),
          ),
        ),
      )(h => ZIO.succeed(h.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, p) => p
          case other                  => throw new AssertionError("Expected TCP: " + other)
        }
        use(port)
      }

  private final case class Collected(frames: List[Int], body: String)

  /**
   * Raw peer that advertises a chosen INITIAL_WINDOW_SIZE, can change it
   * mid-stream, and records every DATA frame length for a response.
   */
  private final class SettingsClient(port: Int, initialWindow: Long)
      extends H2RawClientFixture.RawWireH2Client(port, 5000) {

    private var settings   = List(Setting(Setting.INITIAL_WINDOW_SIZE, initialWindow))
    private val dataFrames = mutable.ListBuffer.empty[Int]
    private val bodyBytes  = mutable.ArrayBuffer.empty[Byte]

    def negotiate(): Unit = {
      out.write(PrefaceBytes)
      out.write(FrameCodec.encode(Settings(ack = false, settings)).toArray)
      out.flush()
      var acked = false
      while (!acked)
        readFrame() match {
          case Settings(false, _) => sendFrame(Settings(ack = true, Nil))
          case Settings(true, _)  => acked = true
          case _                  => ()
        }
    }

    def updateWindow(window: Long): Unit = {
      settings = List(Setting(Setting.INITIAL_WINDOW_SIZE, window))
      sendFrame(Settings(ack = false, settings))
    }

    def request(path: String, streamId: Int): Unit = {
      val fields = List(
        HeaderField(":method", "GET"),
        HeaderField(":path", path),
        HeaderField(":scheme", "http"),
        HeaderField(":authority", "127.0.0.1:" + port),
      )
      sendFrame(Headers(streamId, encoder.encode(fields), endStream = true, endHeaders = true))
    }

    def readHeaders(streamId: Int): Unit = {
      var done = false
      while (!done)
        readFrame() match {
          case h: Headers if h.streamId == streamId => done = true
          case _                                    => ()
        }
    }

    def readNextData(streamId: Int): Int = {
      var length = -1
      while (length < 0)
        readFrame() match {
          case d: Data if d.streamId == streamId =>
            dataFrames += d.data.length
            d.data.foreach(b => bodyBytes += b)
            length = d.data.length
          case _                                 => ()
        }
      length
    }

    def noDataWithin(millis: Int): Boolean = {
      socket.setSoTimeout(millis)
      try {
        var sawData  = false
        val deadline = java.lang.System.nanoTime() + millis * 1000000L
        while (!sawData && java.lang.System.nanoTime() < deadline)
          readFrame() match {
            case _: Data => sawData = true
            case _       => ()
          }
        !sawData
      } catch {
        case _: SocketTimeoutException => true
        case _: EOFException           => false
      } finally socket.setSoTimeout(5000)
    }

    def readRemaining(streamId: Int, replenish: Boolean = false): Collected = readLoop(streamId, replenish)

    def readResponse(streamId: Int): Collected = readLoop(streamId, replenish = true)

    private def readLoop(streamId: Int, replenish: Boolean): Collected = {
      var done = false
      while (!done)
        readFrame() match {
          case d: Data if d.streamId == streamId =>
            dataFrames += d.data.length
            d.data.foreach(b => bodyBytes += b)
            if (d.endStream) done = true
            else if (replenish) sendFrame(WindowUpdate(streamId, d.data.length))
          case _                                 => ()
        }
      Collected(dataFrames.toList, new String(bodyBytes.toArray, "ISO-8859-1"))
    }
  }
}
