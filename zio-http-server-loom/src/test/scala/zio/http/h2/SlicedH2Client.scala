package zio.http.h2

import java.io.{BufferedOutputStream, EOFException, IOException}
import java.net.Socket
import java.nio.charset.StandardCharsets

import scala.collection.mutable

import zio.blocks.chunk.Chunk

import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, HpackDecoder, HpackEncoder}

/**
 * Window-honouring raw HTTP/2 upload client with a fixed DATA slice size and a
 * frame-ordered event log.
 *
 * `H2RawWindowClient` (frozen) is the conformance peer for "does the server
 * grant enough window"; it always sends maximum-size frames. These suites need
 * the opposite knob: the *frame count* per window, from a 1-byte adversarial
 * trickle (WINDOW_UPDATE bound) up to N concurrent 1 MiB streams (load
 * evidence). One client shape serves both:
 *
 *   - `sliceBytes` caps every DATA payload, so a 256 KiB body can be spent as
 *     262144 frames or as 64;
 *   - sends are buffered and flushed per window chunk, so the client's own
 *     syscall count does not dominate a trickle measurement;
 *   - every received WINDOW_UPDATE is logged with its wire position, so a suite
 *     can assert that no per-stream credit follows the peer's END_STREAM;
 *   - several streams can be driven round-robin on one connection, which is
 *     what "N concurrent streams" means for connection-window accounting.
 *
 * It never exceeds either flow-control window: when the budgets are spent it
 * waits for the server's WINDOW_UPDATE, which is exactly the liveness
 * dependency the credit site exists to satisfy.
 */
private[h2] object SlicedH2Client {

  sealed trait Event
  final case class DataSent(streamId: Int, bytes: Int, endStream: Boolean) extends Event
  final case class WindowUpdateFrame(streamId: Int, increment: Int)        extends Event
  final case class ResponseHeaders(streamId: Int)                          extends Event
  final case class ResponseData(streamId: Int, bytes: Int)                 extends Event
  final case class ResetFrame(streamId: Int, code: H2Error.Code)           extends Event
  final case class GoAwayFrame(lastStreamId: Int, code: H2Error.Code)      extends Event

  final case class UploadOutcome(status: Int, body: Chunk[Byte], completed: Boolean) {
    def bodyText: String = new String(body.toArray, StandardCharsets.UTF_8)
  }
}

private[h2] final class SlicedH2Client(port: Int, sliceBytes: Int) extends AutoCloseable {
  import SlicedH2Client._

  private val PrefaceBytes =
    "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

  private val socket = new Socket("127.0.0.1", port)
  socket.setSoTimeout(60000)
  private val rawIn  = socket.getInputStream
  private val out    = new BufferedOutputStream(socket.getOutputStream, 1 << 16)
  private var buf    = Chunk.empty[Byte]

  private val encoder = new HpackEncoder()
  private val decoder = new HpackDecoder()

  private val log              = mutable.ListBuffer.empty[Event]
  private val headers          = mutable.Map.empty[Int, mutable.ListBuffer[HeaderField]]
  private val bodies           = mutable.Map.empty[Int, mutable.ArrayBuffer[Byte]]
  private val ended            = mutable.Set.empty[Int]
  private val streamWindows    = mutable.Map.empty[Int, Long]
  private var connectionWindow = H2Settings.DefaultInitialWindowSize.toLong
  private var serverSettings   = Map.empty[Int, Long]
  private var dataFrames       = 0

  handshake()

  /** Every frame this client sent or received, in wire order. */
  def events: List[Event] = log.toList

  /** DATA frames sent across all streams. */
  def dataFramesSent: Int = dataFrames

  def windowUpdatesFor(streamId: Int): List[Int] =
    log.toList.collect { case WindowUpdateFrame(sid, increment) if sid == streamId => increment }

  def resets: List[(Int, H2Error.Code)] =
    log.toList.collect { case ResetFrame(sid, code) => (sid, code) }

  def goAway: Option[(Int, H2Error.Code)] =
    log.toList.collectFirst { case GoAwayFrame(last, code) => (last, code) }

  def upload(path: String, body: Array[Byte], streamId: Int): UploadOutcome =
    uploadMany(path, body, List(streamId)).getOrElse(
      streamId,
      UploadOutcome(0, Chunk.empty, completed = false),
    )

  /**
   * Uploads `body` on every stream in `streamIds`, round-robin, one connection:
   * the shape a multiplexed peer produces. Returns once every stream's response
   * ended, or a stream failed (reset/GOAWAY/connection loss).
   */
  def uploadMany(path: String, body: Array[Byte], streamIds: List[Int]): Map[Int, UploadOutcome] = {
    streamIds.foreach { streamId =>
      sendHeaders(path, streamId)
      streamWindows.update(streamId, advertisedInitialWindowSize)
    }

    val offsets = mutable.Map.from(streamIds.map(id => id -> 0))
    var stalled = false
    while (!stalled && streamIds.exists(id => offsets(id) < body.length)) {
      var progressed = false
      streamIds.foreach { streamId =>
        val offset = offsets(streamId)
        if (offset < body.length) {
          val available =
            math
              .min(
                sliceBytes.toLong,
                math.min(
                  advertisedMaxFrameSize.toLong,
                  math.min(connectionWindow, streamWindows.getOrElse(streamId, 0L)),
                ),
              )
              .toInt
          if (available > 0) {
            val end       = math.min(offset + available, body.length)
            val endStream = end == body.length
            write(Data(streamId, Chunk.fromArray(java.util.Arrays.copyOfRange(body, offset, end)), endStream))
            log += DataSent(streamId, end - offset, endStream)
            dataFrames += 1
            connectionWindow -= (end - offset).toLong
            streamWindows.update(streamId, streamWindows.getOrElse(streamId, 0L) - (end - offset).toLong)
            offsets.update(streamId, end)
            progressed = true
            if (dataFrames % 4096 == 0) out.flush()
          }
        }
      }
      if (!progressed) {
        out.flush()
        // Every stream is window-blocked: the server owes credit before the
        // upload can continue. A server that never credits shows up here as a
        // socket timeout, which is the stall this client detects.
        if (!awaitWindow(streamIds)) stalled = true
      }
    }
    out.flush()

    if (stalled) streamIds.map(id => id -> UploadOutcome(0, Chunk.empty, completed = false)).toMap
    else awaitResponses(streamIds)
  }

  override def close(): Unit =
    try socket.close()
    catch { case _: IOException => () }

  // ── internals ──────────────────────────────────────────────────────────

  private def advertisedInitialWindowSize: Long =
    serverSettings.getOrElse(Setting.INITIAL_WINDOW_SIZE, H2Settings.DefaultInitialWindowSize)

  private def advertisedMaxFrameSize: Int =
    serverSettings.getOrElse(Setting.MAX_FRAME_SIZE, H2Settings.DefaultMaxFrameSize).toInt

  private def sendHeaders(path: String, streamId: Int): Unit =
    write(
      Headers(
        streamId = streamId,
        headerBlock = encoder.encode(
          List(
            HeaderField(":method", "POST"),
            HeaderField(":path", path),
            HeaderField(":scheme", "http"),
            HeaderField(":authority", s"127.0.0.1:$port"),
          ),
        ),
        endStream = false,
        endHeaders = true,
      ),
    )

  private def write(frame: H2Frame): Unit = {
    out.write(FrameCodec.encode(frame).toArray)
    out.flush()
  }

  /** Reads until at least one WINDOW_UPDATE unblocks one of `streamIds`. */
  private def awaitWindow(streamIds: List[Int]): Boolean = {
    var unblocked = false
    while (!unblocked) {
      if (!readAndApply()) return false
      connectionWindow = math.max(connectionWindow, 0L)
      unblocked = connectionWindow > 0L && streamIds.exists(id => streamWindows.getOrElse(id, 0L) > 0L)
    }
    true
  }

  private def awaitResponses(streamIds: List[Int]): Map[Int, UploadOutcome] = {
    while (streamIds.exists(id => !ended.contains(id))) {
      if (!readAndApply()) {
        return streamIds.map(id => id -> UploadOutcome(0, Chunk.empty, completed = false)).toMap
      }
    }
    streamIds.map { streamId =>
      val status = headers.get(streamId).flatMap(_.find(_.name == ":status")).map(_.value.toInt).getOrElse(0)
      val body   = Chunk.fromArray(bodies.getOrElse(streamId, mutable.ArrayBuffer.empty).toArray)
      streamId -> UploadOutcome(status, body, completed = true)
    }.toMap
  }

  /**
   * Applies one frame; false when the connection ended (GOAWAY, EOF, reset).
   */
  private def readAndApply(): Boolean =
    try {
      readFrame() match {
        case Settings(ack, values) =>
          if (!ack) {
            serverSettings = values.map(setting => setting.id -> setting.value).toMap
            write(Settings(ack = true, Nil))
          }
          true
        case wu: WindowUpdate      =>
          log += WindowUpdateFrame(wu.streamId, wu.increment)
          if (wu.streamId == 0) connectionWindow += wu.increment.toLong
          else
            streamWindows.update(
              wu.streamId,
              streamWindows.getOrElse(wu.streamId, advertisedInitialWindowSize) + wu.increment.toLong,
            )
          true
        case rst: RstStream        =>
          log += ResetFrame(rst.streamId, rst.errorCode)
          false
        case g: GoAway             =>
          log += GoAwayFrame(g.lastStreamId, g.errorCode)
          false
        case h: Headers            =>
          val fields = decoder.decode(h.headerBlock) match {
            case Right(decoded) => decoded
            case Left(error)    => throw new AssertionError("HPACK decode failed: " + error)
          }
          headers.getOrElseUpdate(h.streamId, mutable.ListBuffer.empty) ++= fields
          log += ResponseHeaders(h.streamId)
          if (h.endStream) ended += h.streamId
          true
        case data: Data            =>
          bodies.getOrElseUpdate(data.streamId, mutable.ArrayBuffer.empty) ++= data.data.toArray
          log += ResponseData(data.streamId, data.data.length)
          if (data.endStream) ended += data.streamId
          true
        case _                     => true
      }
    } catch {
      case _: EOFException => false
      case _: IOException  => false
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

  private def handshake(): Unit = {
    out.write(PrefaceBytes)
    out.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
    out.flush()
    var done = false
    while (!done) {
      readFrame() match {
        case Settings(false, values) =>
          serverSettings = values.map(setting => setting.id -> setting.value).toMap
          write(Settings(ack = true, Nil))
        case Settings(true, _)       => done = true
        case wu: WindowUpdate        =>
          log += WindowUpdateFrame(wu.streamId, wu.increment)
          if (wu.streamId == 0) connectionWindow += wu.increment.toLong
        case _                       => ()
      }
    }
  }
}
