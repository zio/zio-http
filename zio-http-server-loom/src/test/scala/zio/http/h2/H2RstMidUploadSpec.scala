package zio.http.h2

import java.io.{EOFException, IOException}
import java.net.Socket
import java.nio.charset.StandardCharsets

import scala.collection.mutable

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, HpackDecoder, HpackEncoder}
import zio.http.ResultType._
import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
  Handler,
  Method,
  Request,
  Response,
  Route,
  Routes,
  Status,
  handler,
}

/**
 * DATA that arrives after a stream is gone must not take the connection down.
 *
 * A peer that is mid-upload when it (or the server) resets a stream keeps
 * sending the bytes it had already committed to the wire. Those frames reach
 * the reader for a stream id whose mux entry was removed, which used to surface
 * as `Unknown stream id` (or a closed-stream mux error) and killed the whole
 * connection - taking every unrelated in-flight stream with it.
 *
 * RFC 9113 section 6.1 classifies DATA on a non-open stream as a stream error;
 * since the stream no longer exists, the only correct handling is to drop the
 * payload. This spec pins that behaviour on the wire: the aborted stream is
 * neither delivered nor reset again, and sibling streams complete normally.
 *
 * The client is a raw socket (preface, SETTINGS, HPACK, hand-built frames) so
 * the exact frame order after RST_STREAM is controlled and observable. Frame
 * helpers are copied from `H2RawBodySpec`/`Http2SettingsWireSpec`; those specs
 * stay untouched.
 */
object H2RstMidUploadSpec extends ZIOSpecDefault {

  private val BodyRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern.GET,
        Handler.succeed(Response.ok),
      ),
      Route(
        RoutePattern(Method.POST, "/echo"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2RstMidUploadSpec")(
      test("DATA after a peer RST_STREAM is drained and the sibling request completes") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new RstMidUploadClient(port)
            try {
              // Stream 1: partial upload, then the peer aborts it.
              client.sendHeaders("POST", "/echo", streamId = 1, endStream = false)
              client.sendData(streamId = 1, bytes(4), endStream = false)
              client.send(RstStream(streamId = 1, errorCode = H2Error.Code.CANCEL))
              // In-flight tail of the aborted upload: two more DATA frames on 1.
              client.sendData(streamId = 1, bytes(4), endStream = false)
              client.sendData(streamId = 1, bytes(4), endStream = true)
              // Unrelated stream must be served normally.
              client.sendHeaders("POST", "/echo", streamId = 3, endStream = false)
              client.sendData(streamId = 3, bytes(8), endStream = true)

              val response = client.awaitResponse(streamId = 3)

              assertTrue(
                response.status == 200,
                response.bodyText == "8",
                !client.wasReset(1),
                !client.sawGoAway,
              )
            } finally client.close()
          }
        }
      },
      test("DATA after our own RST and after a completed exchange are both drained") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new RstMidUploadClient(port)
            try {
              // A request that completes end to end first: its mux entry is
              // removed as soon as both halves close.
              client.sendHeaders("POST", "/echo", streamId = 1, endStream = false)
              client.sendData(streamId = 1, bytes(8), endStream = true)
              val completed = client.awaitResponse(streamId = 1)
              // Late DATA on the completed stream.
              client.sendData(streamId = 1, bytes(4), endStream = false)
              client.sendData(streamId = 1, bytes(4), endStream = true)

              // An upload the server resets itself: two DATA frames past the
              // 1 KiB per-stream cap configured below.
              client.sendHeaders("POST", "/echo", streamId = 3, endStream = false)
              client.sendData(streamId = 3, Chunk.fromArray(Array.fill(1024)(0x41.toByte)), endStream = false)
              client.sendData(streamId = 3, Chunk.fromArray(Array(0x42.toByte)), endStream = false)
              val reset = client.awaitReset(streamId = 3)
              // In-flight tail after the server's RST.
              client.sendData(streamId = 3, bytes(4), endStream = false)
              client.sendData(streamId = 3, bytes(4), endStream = true)

              // A sibling on the same connection still works.
              val sibling = client.roundTrip("GET", "/", streamId = 5)

              assertTrue(
                completed.status == 200,
                completed.bodyText == "8",
                reset == Some(H2Error.Code.FLOW_CONTROL_ERROR),
                sibling.status == 200,
                !client.sawGoAway,
              )
            } finally client.close()
          }
        }
      },
      test("a drained tail does not reset the stream again and later streams keep working") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new RstMidUploadClient(port)
            try {
              client.sendHeaders("POST", "/echo", streamId = 1, endStream = false)
              client.sendData(streamId = 1, bytes(16), endStream = false)
              client.send(RstStream(streamId = 1, errorCode = H2Error.Code.NO_ERROR))
              (2 to 6).foreach(index => client.sendData(streamId = 1, bytes(3), endStream = index == 6))

              val first  = client.roundTrip("GET", "/", streamId = 3)
              val second = client.roundTrip("GET", "/", streamId = 5)
              val resets = client.resets.toList

              assertTrue(
                first.status == 200,
                second.status == 200,
                resets.isEmpty,
                !client.sawGoAway,
              )
            } finally client.close()
          }
        }
      },
      test("trailing HEADERS after a peer RST_STREAM are dropped and the sibling survives") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new RstMidUploadClient(port)
            try {
              client.sendHeaders("POST", "/echo", streamId = 1, endStream = false)
              client.sendData(streamId = 1, bytes(8), endStream = false)
              client.send(RstStream(streamId = 1, errorCode = H2Error.Code.CANCEL))
              // The peer's trailing block races the abort: decode it in HPACK
              // order and drop it instead of re-opening the reset stream or
              // killing the connection.
              client.sendTrailingHeaders(streamId = 1)
              val sibling = client.roundTrip("GET", "/", streamId = 3)
              assertTrue(
                sibling.status == 200,
                client.resets.isEmpty,
                !client.sawGoAway,
              )
            } finally client.close()
          }
        }
      },
      test("peer RST immediately after request HEADERS cancels cleanly and sibling survives") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new RstMidUploadClient(port)
            try {
              client.sendHeaders("POST", "/echo", streamId = 1, endStream = false)
              // Abort before any DATA: the decoded request headers entry must
              // be removed with the stream and the handler must unwind.
              client.send(RstStream(streamId = 1, errorCode = H2Error.Code.CANCEL))
              val sibling = client.roundTrip("GET", "/", streamId = 3)
              assertTrue(sibling.status == 200, client.resets.isEmpty, !client.sawGoAway)
            } finally client.close()
          }
        }
      },
    ) @@ sequential

  private def bytes(count: Int): Chunk[Byte] =
    Chunk.fromArray(Array.fill(count)(0x41.toByte))

  private def withServer[R](use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          zio.http.ServerHandle.live(
            List(
              new H2Transport(
                BodyRoutes,
                Context.empty,
                Connector(bind = BindAddress.localhost(0), maxRequestBodySize = 1024L),
                zio.http.DefectHandler.default,
              ).start(),
            ),
          ),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, value) => value
          case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
        }
        use(port)
      }

  /**
   * Minimal raw HTTP/2 client that can interleave a half-sent body with
   * RST_STREAM and post-RST DATA. Records every reset and GOAWAY the server
   * sends so "no duplicate reset" and "connection survived" are observable.
   */
  private final class RstMidUploadClient(port: Int) extends H2RawClientFixture.RawWireH2Client(port, 10000) {
    private val frameBuffer: mutable.Map[Int, mutable.Queue[H2Frame]] = mutable.Map.empty
    private val resetCodes: mutable.ListBuffer[(Int, H2Error.Code)]   = mutable.ListBuffer.empty
    private var goAwayCode: Option[H2Error.Code]                      = None

    handshake()

    def resets: collection.Seq[(Int, H2Error.Code)] = resetCodes

    def sawGoAway: Boolean = goAwayCode.isDefined

    def wasReset(streamId: Int): Boolean = resetCodes.exists(_._1 == streamId)

    def send(frame: H2Frame): Unit = {
      out.write(FrameCodec.encode(frame).toArray)
      out.flush()
    }

    def sendHeaders(method: String, path: String, streamId: Int, endStream: Boolean): Unit =
      send(
        Headers(
          streamId = streamId,
          headerBlock = encoder.encode(
            List(
              HeaderField(":method", method),
              HeaderField(":path", path),
              HeaderField(":scheme", "http"),
              HeaderField(":authority", s"127.0.0.1:$port"),
            ),
          ),
          endStream = endStream,
          endHeaders = true,
        ),
      )

    def sendData(streamId: Int, data: Chunk[Byte], endStream: Boolean): Unit =
      send(Data(streamId, data, endStream))

    def sendTrailingHeaders(streamId: Int): Unit =
      send(
        Headers(
          streamId = streamId,
          headerBlock = encoder.encode(List(HeaderField("x-checksum", "abc"))),
          endStream = true,
          endHeaders = true,
        ),
      )

    def roundTrip(method: String, path: String, streamId: Int): RawResult = {
      sendHeaders(method, path, streamId, endStream = true)
      awaitResponse(streamId)
    }

    def awaitResponse(streamId: Int): RawResult = {
      val headers = mutable.ListBuffer.empty[HeaderField]
      var body    = Chunk.empty[Byte]
      var done    = false
      while (!done) {
        nextFrameFor(streamId) match {
          case Headers(_, block, end, _, _, _) =>
            decoder.decode(block) match {
              case Right(fields) => headers ++= fields
              case Left(error)   => throw new AssertionError("HPACK decode: " + error)
            }
            done = end
          case Data(_, data, end, _)           =>
            body = body ++ data
            done = end
          case RstStream(sid, code)            =>
            throw new AssertionError(s"Unexpected RST_STREAM($code) on stream $sid")
          case GoAway(_, code, debug)          =>
            throw new AssertionError(s"Unexpected GOAWAY($code): " + new String(debug.toArray))
          case _                               => ()
        }
      }
      val status  = headers
        .find(_.name == ":status")
        .map(_.value.toInt)
        .getOrElse(throw new AssertionError("Missing :status"))
      RawResult(status, headers.toList, body)
    }

    def awaitReset(streamId: Int): Option[H2Error.Code] = {
      var result: Option[H2Error.Code] = None
      while (result.isEmpty) {
        nextFrameFor(streamId) match {
          case RstStream(_, code) => result = Some(code)
          case GoAway(_, code, _) => throw new AssertionError("GOAWAY while waiting for RST_STREAM: " + code)
          case _                  => ()
        }
      }
      result
    }

    private def nextFrameFor(streamId: Int): H2Frame = {
      frameBuffer.get(streamId) match {
        case Some(queue) if queue.nonEmpty => return queue.dequeue()
        case _                             => ()
      }
      while (true) {
        val frame = readFrame()
        frame match {
          case Settings(false, _)                  => send(Settings(ack = true, Nil))
          case Settings(true, _)                   => ()
          case WindowUpdate(_, _)                  => ()
          case RstStream(sid, code)                =>
            resetCodes += ((sid, code))
            return frame
          case GoAway(_, code, _)                  =>
            goAwayCode = Some(code)
            return frame
          case other if other.streamId == streamId =>
            return other
          case other                               =>
            frameBuffer.getOrElseUpdate(other.streamId, mutable.Queue.empty).enqueue(other)
        }
      }
      throw new AssertionError("unreachable")
    }
  }

  private final case class RawResult(status: Int, headers: List[HeaderField], body: Chunk[Byte]) {
    def bodyText: String = new String(body.toArray, StandardCharsets.UTF_8)
  }
}
