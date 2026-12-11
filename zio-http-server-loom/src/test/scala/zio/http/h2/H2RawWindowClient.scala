package zio.http.h2

import java.io.{EOFException, IOException}
import java.net.{Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets

import scala.collection.mutable

import zio.blocks.chunk.Chunk

import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, HpackDecoder, HpackEncoder}

/**
 * Raw HTTP/2 client that speaks the wire protocol directly and *honours* the
 * server's flow-control windows: it reads the server's SETTINGS
 * (INITIAL_WINDOW_SIZE, MAX_FRAME_SIZE), tracks the connection send window
 * (starting at the RFC 9113 default 65535) plus the per-stream send window, and
 * never sends a DATA frame that does not fit both.
 *
 * This is the conformance peer the shipped specs lacked: the older raw clients
 * ignore windows entirely, which is exactly why "the server never sends
 * WINDOW_UPDATE" went unnoticed - a client that ignores windows cannot stall.
 * With `honorWindows = false` the same client models the opposite case: a
 * non-compliant peer flooding bytes past the advertised window.
 *
 * Frame-building and HPACK helpers are copied from `Http2SettingsWireSpec` and
 * `H2RawBodySpec` (their frozen files are never edited). Response HEADERS are
 * HPACK-decoded in wire-arrival order and buffered already decoded, so
 * multiplexed responses cannot desync the client's decoder.
 */
final class H2RawWindowClient(val port: Int) extends AutoCloseable {
  import H2RawWindowClient._

  private val PrefaceBytes =
    "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

  private val socket               = new Socket("127.0.0.1", port)
  socket.setSoTimeout(20000)
  private val out                  = socket.getOutputStream
  private val rawIn                = socket.getInputStream
  private var buf                  = Chunk.empty[Byte]
  private val encoder              = new HpackEncoder()
  private val decoder              = new HpackDecoder()
  private val buffered             = mutable.Map.empty[Int, mutable.Queue[ResponseEvent]]
  private val windows              = mutable.ListBuffer.empty[(Int, Int)]
  private val resetCodes           = mutable.ListBuffer.empty[(Int, H2Error.Code)]
  private var goAwayFrame          = Option.empty[(Int, H2Error.Code)]
  private var serverSetting        = Map.empty[Int, Long]
  private var streamSendWindows    = mutable.Map.empty[Int, Long]
  private var connectionSendWindow = H2Settings.DefaultInitialWindowSize
  private var framesSent           = 0

  handshake()

  /** SETTINGS the server advertised, keyed by setting id. */
  def serverSettings: Map[Int, Long] = serverSetting

  /** Advertised per-stream INITIAL_WINDOW_SIZE (the peer's send allowance). */
  def advertisedInitialWindowSize: Long =
    serverSetting.getOrElse(Setting.INITIAL_WINDOW_SIZE, H2Settings.DefaultInitialWindowSize)

  def advertisedMaxFrameSize: Int =
    serverSetting.getOrElse(Setting.MAX_FRAME_SIZE, H2Settings.DefaultMaxFrameSize).toInt

  /** Every WINDOW_UPDATE the server sent, in arrival order. */
  def windowUpdates: List[(Int, Int)] = windows.toList

  def windowUpdatesFor(streamId: Int): List[Int] =
    windows.toList.collect { case (sid, increment) if sid == streamId => increment }

  def windowUpdateBytesFor(streamId: Int): Long = windowUpdatesFor(streamId).foldLeft(0L)(_ + _.toLong)

  def resets: List[(Int, H2Error.Code)] = resetCodes.toList

  def resetFor(streamId: Int): Option[H2Error.Code] =
    resetCodes.toList.collectFirst { case (sid, code) if sid == streamId => code }

  def goAway: Option[(Int, H2Error.Code)] = goAwayFrame

  def dataFramesSent: Int = framesSent

  /** Uploads `body` on `streamId` and waits for the response. */
  def upload(path: String, body: Chunk[Byte], streamId: Int, honorWindows: Boolean = true): UploadOutcome = {
    sendHeaders("POST", path, streamId, endStream = body.isEmpty)
    streamSendWindows.update(streamId, advertisedInitialWindowSize)
    var offset       = 0
    var rejected     = false
    var writeFailure = false
    while (offset < body.length && !rejected && !writeFailure) {
      val available =
        if (!honorWindows) advertisedMaxFrameSize
        else {
          val streamWindow = streamSendWindows.getOrElse(streamId, 0L)
          math.min(advertisedMaxFrameSize.toLong, math.min(connectionSendWindow, streamWindow)).toInt
        }
      if (available <= 0) {
        // Windows exhausted: the only way forward is a WINDOW_UPDATE from the
        // server. A reset/GOAWAY ends the upload; a quiet server surfaces as a
        // socket timeout, which is the stall this client exists to detect.
        try {
          if (!pumpOnce(streamId)) rejected = true
        } catch {
          case _: EOFException => writeFailure = true
          case _: IOException  => writeFailure = true
        }
      } else {
        val end       = math.min(offset + available, body.length)
        val endStream = end == body.length
        try {
          send(Data(streamId, body.slice(offset, end), endStream))
          framesSent += 1
          val sent = end - offset
          connectionSendWindow -= sent.toLong
          streamSendWindows.update(streamId, streamSendWindows.getOrElse(streamId, 0L) - sent.toLong)
          offset = end
        } catch {
          case _: IOException => writeFailure = true
        }
      }
    }

    if (rejected || writeFailure) UploadOutcome(status = 0, body = Chunk.empty, completed = false)
    else awaitResponse(streamId)
  }

  /** Simple GET with no request body. */
  def get(path: String, streamId: Int): UploadOutcome = {
    sendHeaders("GET", path, streamId, endStream = true)
    awaitResponse(streamId)
  }

  /**
   * Sends a frame without flow-control bookkeeping (models a non-compliant
   * peer).
   */
  def sendUnchecked(frame: H2Frame): Unit = send(frame)

  /**
   * Sends request HEADERS without flow-control bookkeeping (models a
   * non-compliant peer).
   */
  def sendUncheckedHeaders(method: String, path: String, streamId: Int, endStream: Boolean): Unit =
    sendHeaders(method, path, streamId, endStream)

  def awaitResponse(streamId: Int): UploadOutcome = {
    val headers = mutable.ListBuffer.empty[HeaderField]
    var body    = Chunk.empty[Byte]
    var done    = false
    while (!done) {
      nextEventFor(streamId) match {
        case BufferedHeaders(fields, end) =>
          headers ++= fields
          done = end
        case BufferedData(data, end)      =>
          body = body ++ data
          done = end
        case BufferedReset(_)             =>
          return UploadOutcome(status = 0, body = Chunk.empty, completed = false)
        case BufferedGoAway(_)            =>
          return UploadOutcome(status = 0, body = Chunk.empty, completed = false)
      }
    }
    val status  = headers
      .find(_.name == ":status")
      .map(_.value.toInt)
      .getOrElse(throw new AssertionError("Missing :status"))
    UploadOutcome(status, body, completed = true)
  }

  /**
   * Reads whatever the server still sends until it stays quiet for
   * `quietMillis`. Used to prove that no WINDOW_UPDATE follows a stream's
   * END_STREAM or a teardown.
   */
  def readUntilQuiet(quietMillis: Int): List[H2Frame] = {
    val previous = socket.getSoTimeout
    socket.setSoTimeout(quietMillis)
    val frames   = List.newBuilder[H2Frame]
    var done     = false
    while (!done) {
      try {
        readFrame() match {
          case Settings(false, _)            => send(Settings(ack = true, Nil))
          case wu: WindowUpdate              =>
            windows += ((wu.streamId, wu.increment))
            applyWindowUpdate(wu.streamId, wu.increment)
          case g: GoAway                     =>
            goAwayFrame = Some((g.lastStreamId, g.errorCode))
            frames += g
          case r: RstStream                  =>
            resetCodes += ((r.streamId, r.errorCode))
            frames += r
          case Headers(_, block, _, _, _, _) =>
            // Decode in wire order even though the result is discarded.
            decoder.decode(block) match {
              case Right(_)    => ()
              case Left(error) => throw new AssertionError("HPACK decode: " + error)
            }
          case other                         => frames += other
        }
      } catch {
        case _: SocketTimeoutException => done = true
        case _: EOFException           => done = true
        case _: IOException            => done = true
      }
    }
    socket.setSoTimeout(previous)
    frames.result()
  }

  override def close(): Unit =
    try socket.close()
    catch { case _: IOException => () }

  // ── internals ────────────────────────────────────────────────────────────

  private def sendHeaders(method: String, path: String, streamId: Int, endStream: Boolean): Unit =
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

  private def send(frame: H2Frame): Unit = {
    out.write(FrameCodec.encode(frame).toArray)
    out.flush()
  }

  private def readFrame(): H2Frame = {
    while (true) {
      FrameCodec.decode(buf) match {
        case Right((frame, rest))           =>
          buf = rest
          return frame
        case Left(H2Error.InsufficientData) =>
          val tmp  = new Array[Byte](16384)
          val read = rawIn.read(tmp)
          if (read < 0) throw new EOFException("Connection closed")
          buf = buf ++ Chunk.fromArray(java.util.Arrays.copyOf(tmp, read))
        case Left(error)                    =>
          throw new AssertionError("Frame decode error: " + error)
      }
    }
    throw new AssertionError("unreachable")
  }

  /**
   * Reads and applies exactly one frame. Returns false when `streamId` is gone
   * (its RST_STREAM or a GOAWAY arrived); HEADERS blocks are HPACK-decoded in
   * wire-arrival order (RFC 7541 2.3.2), and events are buffered undelivered.
   */
  private def readAndApplyOne(streamId: Int): Boolean =
    readFrame() match {
      case Settings(false, _)                =>
        send(Settings(ack = true, Nil))
        true
      case Settings(true, _)                 => true
      case wu: WindowUpdate                  =>
        windows += ((wu.streamId, wu.increment))
        applyWindowUpdate(wu.streamId, wu.increment)
        true
      case rst: RstStream                    =>
        resetCodes += ((rst.streamId, rst.errorCode))
        rst.streamId != streamId
      case g: GoAway                         =>
        goAwayFrame = Some((g.lastStreamId, g.errorCode))
        false
      case Headers(sid, block, end, _, _, _) =>
        val fields = decoder.decode(block) match {
          case Right(decoded) => decoded
          case Left(error)    => throw new AssertionError("HPACK decode: " + error)
        }
        buffered.getOrElseUpdate(sid, mutable.Queue.empty).enqueue(BufferedHeaders(fields, end))
        true
      case Data(sid, data, end, _)           =>
        buffered.getOrElseUpdate(sid, mutable.Queue.empty).enqueue(BufferedData(data, end))
        true
      case _                                 => true
    }

  /**
   * Reads until one event for `streamId` is available, applying every absorbed
   * frame on the way.
   */
  private def nextEventFor(streamId: Int): ResponseEvent = {
    val queue = buffered.get(streamId)
    if (queue.exists(_.nonEmpty)) return queue.get.dequeue()
    while (true) {
      if (!readAndApplyOne(streamId)) {
        return resetCodes.collectFirst { case (sid, code) if sid == streamId => BufferedReset(code) }
          .getOrElse(BufferedGoAway(goAwayFrame.map(_._2).getOrElse(H2Error.Code.NO_ERROR)))
      }
      val next = buffered.get(streamId)
      if (next.exists(_.nonEmpty)) return next.get.dequeue()
    }
    throw new AssertionError("unreachable")
  }

  /** Absorbs one frame so the caller can re-evaluate its window budget. */
  private def pumpOnce(streamId: Int): Boolean = readAndApplyOne(streamId)

  private def applyWindowUpdate(streamId: Int, increment: Int): Unit =
    if (streamId == 0) connectionSendWindow += increment.toLong
    else
      streamSendWindows.update(
        streamId,
        streamSendWindows.getOrElse(streamId, advertisedInitialWindowSize) + increment.toLong,
      )

  private def handshake(): Unit = {
    out.write(PrefaceBytes)
    out.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
    out.flush()
    var done = false
    while (!done) {
      readFrame() match {
        case Settings(false, values)           =>
          serverSetting = values.map(setting => setting.id -> setting.value).toMap
          send(Settings(ack = true, Nil))
        case Settings(true, _)                 => done = true
        case wu: WindowUpdate                  =>
          windows += ((wu.streamId, wu.increment))
          applyWindowUpdate(wu.streamId, wu.increment)
        case Headers(sid, block, end, _, _, _) =>
          val fields = decoder.decode(block) match {
            case Right(decoded) => decoded
            case Left(error)    => throw new AssertionError("HPACK decode: " + error)
          }
          buffered.getOrElseUpdate(sid, mutable.Queue.empty).enqueue(BufferedHeaders(fields, end))
        case _                                 => ()
      }
    }
  }
}

object H2RawWindowClient {

  final case class UploadOutcome(status: Int, body: Chunk[Byte], completed: Boolean) {
    def bodyText: String = new String(body.toArray, StandardCharsets.UTF_8)
  }

  private sealed trait ResponseEvent
  private final case class BufferedHeaders(fields: List[HeaderField], endStream: Boolean) extends ResponseEvent
  private final case class BufferedData(data: Chunk[Byte], endStream: Boolean)            extends ResponseEvent
  private final case class BufferedReset(errorCode: H2Error.Code)                         extends ResponseEvent
  private final case class BufferedGoAway(errorCode: H2Error.Code)                        extends ResponseEvent
}
