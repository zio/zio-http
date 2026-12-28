package zio.http

import java.io.IOException

import zio.blocks.chunk.Chunk
import zio.blocks.streams.BodyStreamSupport
import zio.blocks.streams.io.Reader
import zio.http.h2.H2Error
import zio.http.h2.H2Frame
import zio.http.h2.H2Frame._
import zio.http.h2.Setting

/**
 * Pull cursor over a request [[Body]].
 *
 * A body that already knows its bytes (`knownChunk`) is sliced in place, so the
 * common in-memory request never copies the whole body. A streaming body is
 * pulled through a blocking [[Reader]] at most `max` bytes at a time; the
 * reader is opened lazily and closed when the upload finishes or aborts, so
 * stream finalizers run on every path. Nothing is preloaded into memory.
 */
private[http] final class BodyUpload(val body: Body) extends AutoCloseable {
  private val stream                                 = body.toStream
  private val knownChunk                             = stream.knownChunk
  val knownLength: Option[Long]                      = stream.knownLength.orElse(knownChunk.map(_.length.toLong))
  val knownEmpty: Boolean                            = knownChunk.exists(_.isEmpty) || stream.knownLength.contains(0L)
  private var reader: Reader.SyncReader[Byte] | Null = null
  private var position                               = 0

  /**
   * Returns the next non-empty chunk of at most `max` bytes, or `Chunk.empty`
   * at EOF.
   */
  def next(max: Int): Chunk[Byte] =
    if (max <= 0) Chunk.empty
    else
      knownChunk match {
        case Some(chunk) =>
          if (position >= chunk.length) Chunk.empty
          else {
            val count = math.min(max, chunk.length - position)
            val piece =
              if (position == 0 && count == chunk.length) chunk
              else chunk.slice(position, position + count)
            position += count
            piece
          }
        case None        =>
          var r      = reader
          if (r == null) {
            r = BodyStreamSupport.blockingReader(stream)
            reader = r
          }
          val buffer = new Array[Byte](max)
          val read   = r.readBytes(buffer, 0, max)
          if (read <= 0) Chunk.empty
          else if (read == max) Chunk.fromArray(buffer)
          else Chunk.fromArray(java.util.Arrays.copyOf(buffer, read))
      }

  override def close(): Unit = {
    val r = reader
    if (r != null) {
      reader = null
      r.close()
    }
  }
}

/**
 * Frames received while the request upload is still in flight, in wire order,
 * for the response reader to consume before it reads the socket.
 *
 * Upload reads the socket only while waiting for send-window credit (or for a
 * control frame that ends the upload). Anything else the peer sent early -
 * response HEADERS, CONTINUATION, DATA, trailers - is queued here rather than
 * dropped. Data bytes are accounted against the response cap while queued, so
 * an early response cannot force unbounded buffering before the cap applies.
 */
private[http] object UploadResponseBuffer {
  private val FrameOverheadBytes       = 32L
  private val ExtraQueueAllowanceBytes = 256L * 1024L
  private val MaxFramesHardCap         = 65536L
  private val DefaultMaxFrameBodyBytes = 16384L

  private def wirePayloadBytes(frame: H2Frame): Long =
    frame match {
      case Data(_, data, _, padLength)                  =>
        data.length.toLong + (if (padLength >= 0) 1L + padLength.toLong else 0L)
      case Headers(_, block, _, _, priority, padLength) =>
        block.length.toLong + (if (priority.isDefined) 5L else 0L) +
          (if (padLength > 0) 1L + padLength.toLong else 0L)
      case Continuation(_, block, _)                    =>
        block.length.toLong
      case PushPromise(_, _, block, _, padLength)       =>
        block.length.toLong + 4L + (if (padLength > 0) 1L + padLength.toLong else 0L)
      case Ping(_, data)                                =>
        data.length.toLong
      case RstStream(_, _)                              =>
        4L
      case WindowUpdate(_, _)                           =>
        4L
      case Settings(_, settings)                        =>
        settings.size.toLong * 6L
      case Priority(_, _, _, _)                         =>
        5L
      case GoAway(_, _, debugData)                      =>
        8L + debugData.length.toLong
    }

  private[http] def accountedBytes(frame: H2Frame): Long =
    FrameOverheadBytes + wirePayloadBytes(frame)
}

private[http] final class UploadResponseBuffer(val streamId: Int, maxDataBytes: Long = Long.MaxValue) {
  import UploadResponseBuffer._

  private val frames      = new java.util.ArrayDeque[H2Frame]()
  private var complete    = false
  private var bufferedLen = 0L
  private var queuedBytes = 0L
  private var queuedCount = 0

  private val effectiveBodyCap: Long =
    if (maxDataBytes > 0L && maxDataBytes < Long.MaxValue) maxDataBytes
    else ClientConfig.DefaultMaxResponseBodySize

  private val maxQueuedBytes: Long =
    if (effectiveBodyCap > Long.MaxValue - ExtraQueueAllowanceBytes) Long.MaxValue
    else effectiveBodyCap + ExtraQueueAllowanceBytes

  private val maxQueuedFrames: Int = {
    val bodyFrames = math.min(MaxFramesHardCap, math.max(1L, (effectiveBodyCap - 1L) / DefaultMaxFrameBodyBytes + 1L))
    math.max(1024L, math.min(MaxFramesHardCap, bodyFrames + 64L)).toInt
  }

  /** True once a frame for this stream carried END_STREAM. */
  def responseComplete: Boolean = complete

  def poll(): H2Frame | Null = {
    val frame = frames.pollFirst()
    if (frame != null) {
      queuedCount -= 1
      queuedBytes -= accountedBytes(frame)
      if (queuedBytes < 0L) queuedBytes = 0L
    }
    frame
  }

  def buffer(frame: H2Frame): Unit = {
    frame match {
      case PushPromise(_, _, _, _, _)      =>
        throw new IOException("HTTP/2 protocol error: server push is disabled (SETTINGS_ENABLE_PUSH=0)")
      case _ if frame.streamId != streamId =>
        throw new IOException(
          s"HTTP/2 protocol error: frame for inactive stream ${frame.streamId} (active stream is $streamId)",
        )
      case _                               => ()
    }
    val frameBytes = accountedBytes(frame)
    if (queuedCount + 1 > maxQueuedFrames)
      throw new IOException(
        s"HTTP/2 early response exceeded queued frame bound ($maxQueuedFrames frames on stream $streamId)",
      )
    if (frameBytes > maxQueuedBytes - queuedBytes)
      throw new IOException(
        s"HTTP/2 early response exceeded queued byte bound ($maxQueuedBytes bytes on stream $streamId)",
      )
    frame match {
      case Data(`streamId`, data, endStream, padLength)            =>
        // Data bytes count against the response body cap; padding counts
        // against the aggregate queue byte budget above (via accountedBytes).
        bufferedLen += data.length.toLong
        if (bufferedLen > maxDataBytes) throw ResponseBodyTooLarge(maxDataBytes)
        if (endStream) complete = true
      case Headers(`streamId`, _, endStream, _, _, _) if endStream =>
        complete = true
      case _                                                       =>
        ()
    }
    frames.addLast(frame)
    queuedCount += 1
    queuedBytes += frameBytes
  }
}

/**
 * Typed stream-reset observation so the pooled leg can distinguish a
 * server-safe retryable REFUSED_STREAM (before request commit) from other
 * failures without string matching.
 */
private[http] final class H2StreamResetException(val code: H2Error.Code, message: String) extends IOException(message)

/**
 * Upload-side inbound demultiplexer shared by the one-shot and pooled legs.
 *
 * During a request upload the only reason to read the socket is flow control or
 * a protocol event that must stop the upload:
 *   - WINDOW_UPDATE credits the connection or active stream send window;
 *   - PING/SETTINGS are acknowledged (SETTINGS also updates negotiated limits);
 *   - RST_STREAM for the active stream aborts the upload unless a complete
 *     response was already buffered (the peer's response-first reset);
 *   - GOAWAY poisons the connection and aborts the upload unless a complete
 *     response was already buffered;
 *   - a bounded set of response frames for the active stream is queued for the
 *     response reader instead of dropped (aggregate byte and frame-count caps
 *     apply, with DATA padding charged as wire bytes);
 *   - frames for inactive streams and server PUSH_PROMISE are protocol errors.
 *
 * All frame writes go through `writeControl`, which supplies the caller's write
 * lock; the demux itself holds no lock while reading or buffering.
 */
private[http] final class UploadDemux(
  val streamId: Int,
  val pending: UploadResponseBuffer,
  readRawFrame: () => H2Frame,
  writeControl: H2Frame => Unit,
  onConnWindow: Int => Unit,
  onStreamWindow: Int => Unit,
  onSettings: List[Setting] => Unit,
  markDead: () => Unit,
  isCancelled: () => Boolean,
  failCancelled: () => Nothing,
) {

  private def protocolError(message: String): Nothing = {
    markDead()
    throw new IOException("HTTP/2 protocol error: " + message)
  }

  /**
   * Blocks reading frames until both send windows are positive, a complete
   * early response has been buffered, or cancellation wins.
   */
  def awaitSendWindow(connWindow: () => Int, streamWindow: () => Int): Unit =
    while (connWindow() <= 0 || streamWindow() <= 0) {
      if (pending.responseComplete) return
      if (isCancelled()) failCancelled()
      pumpOne()
    }

  /** Reads and dispatches exactly one inbound frame. */
  def pumpOne(): Unit = {
    if (isCancelled()) failCancelled()
    readRawFrame() match {
      case WindowUpdate(0, increment)          =>
        onConnWindow(increment)
      case WindowUpdate(`streamId`, increment) =>
        onStreamWindow(increment)
      case WindowUpdate(_, _)                  =>
        () // late/stale stream credit: irrelevant to this upload
      case Ping(false, data)           =>
        writeControl(Ping(ack = true, data))
      case Settings(false, settings)   =>
        onSettings(settings)
        writeControl(Settings(ack = true, Nil))
      case Settings(true, _)           =>
        ()
      case RstStream(`streamId`, code) =>
        if (pending.responseComplete) () // response-first NO_ERROR reset: response wins
        else throw new H2StreamResetException(code, "HTTP/2 stream reset while sending request body: " + code)
      case RstStream(_, _)             =>
        () // late reset for a previously closed pooled stream
      case GoAway(_, code, _)                                 =>
        markDead()
        if (pending.responseComplete) () // complete early response is still deliverable
        else throw new IOException("HTTP/2 connection closed (GOAWAY) while sending request body: " + code)
      case PushPromise(_, _, _, _, _)                         =>
        protocolError("server push is disabled (SETTINGS_ENABLE_PUSH=0)")
      case Data(other, _, _, _) if other != streamId          =>
        protocolError(s"DATA for inactive stream $other (active stream is $streamId)")
      case Headers(other, _, _, _, _, _) if other != streamId =>
        protocolError(s"HEADERS for inactive stream $other (active stream is $streamId)")
      case Continuation(other, _, _) if other != streamId     =>
        protocolError(s"CONTINUATION for inactive stream $other (active stream is $streamId)")
      case Priority(_, _, _, _)                               =>
        () // stream scheduling hint: no response payload to queue
      case frame =>
        pending.buffer(frame)
    }
  }
}

private[http] object H2Upload {

  /**
   * Streams `upload` as DATA frames under flow control, pulling the next chunk
   * outside any write lock. Returns true when the request body (or its terminal
   * END_STREAM) was fully flushed, false when the upload stopped because a
   * complete early response was buffered.
   */
  def send(
    streamId: Int,
    upload: BodyUpload,
    demux: UploadDemux,
    maxFrameSize: () => Int,
    connWindow: () => Int,
    streamWindow: () => Int,
    takeConnWindow: Int => Unit,
    takeStreamWindow: Int => Unit,
    writeData: (Chunk[Byte], Boolean) => Unit,
    onCommitted: () => Unit,
    isCancelled: () => Boolean,
    failCancelled: () => Nothing,
  ): Boolean = {
    if (upload.knownEmpty) return true
    val declaredTotal = upload.knownLength.filter(_ > 0L)
    var chunk         = Chunk.empty[Byte]
    var offset        = 0
    var eof           = false
    var sent          = 0L
    var done          = false
    var completed     = true

    while (!done) {
      if (isCancelled()) failCancelled()
      if (demux.pending.responseComplete) {
        completed = false
        done = true
      } else if (offset < chunk.length) {
        while ((connWindow() <= 0 || streamWindow() <= 0) && !demux.pending.responseComplete) {
          demux.awaitSendWindow(connWindow, streamWindow)
        }
        if (demux.pending.responseComplete) {
          completed = false
          done = true
        } else {
          val maxFrame    = maxFrameSize()
          val length      = math.min(
            chunk.length - offset,
            math.min(maxFrame, math.min(connWindow(), streamWindow())),
          )
          val lastOfChunk = offset + length == chunk.length
          val endStream   = declaredTotal.exists(total => sent + length == total) && lastOfChunk
          val piece       =
            if (offset == 0 && length == chunk.length) chunk
            else chunk.slice(offset, offset + length)
          onCommitted()
          writeData(piece, endStream)
          takeConnWindow(length)
          takeStreamWindow(length)
          sent += length
          offset += length
          if (endStream) done = true
        }
      } else if (eof) {
        // Unknown-length (or unterminated) stream: close with a terminal empty
        // DATA frame so END_STREAM is on the final frame.
        onCommitted()
        writeData(Chunk.empty, true)
        done = true
      } else {
        // Do not pull the next body chunk while send credit is zero: keeps at
        // most one maxFrameSize chunk staged and leaves the body stream
        // untouched across a retryable pre-DATA failure.
        while ((connWindow() <= 0 || streamWindow() <= 0) && !demux.pending.responseComplete) {
          demux.awaitSendWindow(connWindow, streamWindow)
        }
        if (demux.pending.responseComplete) {
          completed = false
          done = true
        } else {
          val nextChunk = upload.next(maxFrameSize())
          if (nextChunk.isEmpty) eof = true
          else {
            chunk = nextChunk
            offset = 0
          }
        }
      }
    }
    completed
  }
}
