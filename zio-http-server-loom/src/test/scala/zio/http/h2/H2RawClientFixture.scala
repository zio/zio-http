package zio.http.h2

import java.io.EOFException
import java.net.Socket
import java.nio.charset.StandardCharsets

import scala.collection.mutable

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestResult

import zio.http.{BindAddress, BoundAddress, Connector, DefectHandler, Handler, Response, Route, Routes, ServerHandle}
import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, HpackDecoder, HpackEncoder}

/**
 * Shared raw-protocol fixture for behavior-named H2 specs: a real H2Transport
 * bound to an ephemeral port plus a minimal raw HTTP/2 client speaking the wire
 * protocol (preface, SETTINGS, HPACK, multiplexed streams).
 */

object H2RawClientFixture {

  val SimpleRoutes: Routes[Any] =
    Routes(Route(RoutePattern.GET, Handler.succeed(Response.ok)))

  def withRawServer[R](
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    withRawServer(SimpleRoutes)(use)

  def withRawServer[R](routes: Routes[Any])(
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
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

  def toStreamHelper(
    result: zio.blocks.mux.MuxStream[Int, H2Frame, H2Frame] | zio.blocks.mux.MuxError,
  ): zio.blocks.mux.MuxStream[Int, H2Frame, H2Frame] =
    result match {
      case error: zio.blocks.mux.MuxError => throw new AssertionError("Expected MuxStream: " + error)
      case stream: zio.blocks.mux.MuxStream[Int, H2Frame, H2Frame] => stream
    }

  /**
   * Shared raw HTTP/2 wire plumbing for test clients: TCP socket, preface and
   * SETTINGS handshake, HPACK codecs, frame encode/decode, and clean close.
   * Specs layer their specific stream/event bookkeeping on top.
   */
  abstract class RawWireH2Client(val port: Int, initialTimeoutMs: Int = 20000) extends AutoCloseable {
    protected val PrefaceBytes =
      "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

    val socket: Socket    = new Socket("127.0.0.1", port)
    socket.setSoTimeout(initialTimeoutMs)
    protected val out     = socket.getOutputStream
    protected val rawIn   = socket.getInputStream
    protected var buf     = Chunk.empty[Byte]
    protected val encoder = new HpackEncoder()
    protected val decoder = new HpackDecoder()

    protected def onServerSettings(values: List[Setting]): Unit = ()

    protected final def handshake(): Unit = {
      out.write(PrefaceBytes)
      out.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
      out.flush()
      var acked = false
      while (!acked)
        readFrame() match {
          case Settings(false, values) =>
            onServerSettings(values)
            sendFrame(Settings(ack = true, Nil))
          case Settings(true, _)       => acked = true
          case _                       => ()
        }
    }

    def sendFrame(frame: H2Frame): Unit   = sendRaw(FrameCodec.encode(frame).toArray)
    def sendRaw(bytes: Array[Byte]): Unit = { out.write(bytes); out.flush() }

    def readFrame(): H2Frame = {
      while (true) {
        FrameCodec.decode(buf) match {
          case Right((frame, rest))           =>
            buf = rest
            return frame
          case Left(H2Error.InsufficientData) =>
            val tmp = new Array[Byte](16384)
            val n   = rawIn.read(tmp)
            if (n < 0) throw new EOFException("Connection closed")
            buf = buf ++ Chunk.fromArray(java.util.Arrays.copyOf(tmp, n))
          case Left(err)                      =>
            throw new AssertionError("Frame decode error: " + err)
        }
      }
      throw new AssertionError("unreachable")
    }

    override def close(): Unit =
      try socket.close()
      catch { case _: java.io.IOException => () }
  }

  final class RawH2Client(port: Int) extends RawWireH2Client(port, 20000) {

    /**
     * Buffer for frames received for streams not yet awaited. Maps streamId ->
     * queue of decoded frame events. HEADERS blocks MUST be HPACK-decoded in
     * wire-arrival order (RFC 7541 section 2.3.2), so we decode them eagerly as
     * they come off the wire and buffer the already-decoded header fields
     * rather than the raw block; decoding a buffered block later, out of wire
     * order, would desync this client's single HPACK decoder dynamic table.
     */
    private val frameBuffer: mutable.Map[Int, scala.collection.mutable.Queue[BufferedFrame]] =
      mutable.Map.empty

    handshake()

    def readNextMeaningfulFrame(): H2Frame = {
      var result: H2Frame = null
      while (result == null) {
        readFrame() match {
          case s: Settings     => if (!s.ack) sendFrame(Settings(ack = true, Nil))
          case _: WindowUpdate => ()
          case other           => result = other
        }
      }
      result
    }

    def roundTrip(method: String, path: String, body: Chunk[Byte], streamId: Int): RawResponse =
      roundTripWithHeaders(method, path, Nil, body, streamId)

    def roundTripWithHeaders(
      method: String,
      path: String,
      headers: List[(String, String)],
      body: Chunk[Byte],
      streamId: Int,
      dataChunkSize: Int = Int.MaxValue,
    ): RawResponse = {
      val fields =
        List(
          HeaderField(":method", method),
          HeaderField(":path", path),
          HeaderField(":scheme", "http"),
          HeaderField(":authority", s"127.0.0.1:$port"),
        ) ++ headers.map { case (name, value) => HeaderField(name, value) }
      sendFrame(
        Headers(
          streamId = streamId,
          headerBlock = encoder.encode(fields),
          endStream = body.isEmpty,
          endHeaders = true,
        ),
      )
      if (body.nonEmpty) {
        val size = math.max(1, dataChunkSize)
        var pos  = 0
        while (pos < body.length) {
          val end   = math.min(body.length, pos + size)
          val chunk = body.slice(pos, end)
          sendFrame(Data(streamId, chunk, endStream = end == body.length))
          pos = end
        }
      }
      awaitResponse(streamId)
    }

    def awaitResponse(streamId: Int): RawResponse = {
      val hdrs   = mutable.ListBuffer.empty[HeaderField]
      var body   = Chunk.empty[Byte]
      var done   = false
      while (!done) {
        val event = frameBuffer.get(streamId) match {
          case Some(queue) if queue.nonEmpty => Some(queue.dequeue())
          case _                             => readAndBufferNextEvent(streamId)
        }

        event.foreach {
          case BufferedHeaders(fields, end) => hdrs ++= fields; done = end
          case BufferedData(data, end)      => body = body ++ data; done = end
        }
      }
      val status = hdrs
        .find(_.name == ":status")
        .map(_.value.toInt)
        .getOrElse(throw new AssertionError("Missing :status"))
      RawResponse(status, hdrs.toList, body)
    }

    /**
     * Reads the next frame off the wire, HPACK-decoding HEADERS immediately (in
     * wire-arrival order). If the frame is for `streamId`, returns the decoded
     * event; otherwise buffers it under its stream id and keeps reading.
     */
    private def readAndBufferNextEvent(streamId: Int): Option[BufferedFrame] = {
      while (true) {
        readFrame() match {
          case Settings(false, _)                => sendFrame(Settings(ack = true, Nil))
          case Settings(true, _)                 => ()
          case _: WindowUpdate                   => ()
          case Headers(sid, block, end, _, _, _) =>
            val fields = decoder.decode(block) match {
              case Right(h) => h
              case Left(e)  => throw new AssertionError("HPACK decode: " + e)
            }
            val event  = BufferedHeaders(fields, end)
            if (sid == streamId) return Some(event)
            else frameBuffer.getOrElseUpdate(sid, scala.collection.mutable.Queue.empty).enqueue(event)
          case Data(sid, data, end, _)           =>
            val event = BufferedData(data, end)
            if (sid == streamId) return Some(event)
            else frameBuffer.getOrElseUpdate(sid, scala.collection.mutable.Queue.empty).enqueue(event)
          case GoAway(_, code, dbg)              =>
            throw new AssertionError(s"GOAWAY: $code ${new String(dbg.toArray)}")
          case _                                 => ()
        }
      }
      None
    }

  }

  final case class RawResponse(status: Int, headers: List[HeaderField], body: Chunk[Byte]) {
    def bodyText: String = new String(body.toArray, StandardCharsets.UTF_8)

    def header(name: String): Option[String] =
      headers.find(_.name.equalsIgnoreCase(name)).map(_.value)
  }

  private sealed trait BufferedFrame
  private final case class BufferedHeaders(fields: List[HeaderField], endStream: Boolean) extends BufferedFrame
  private final case class BufferedData(data: Chunk[Byte], endStream: Boolean)            extends BufferedFrame
}
