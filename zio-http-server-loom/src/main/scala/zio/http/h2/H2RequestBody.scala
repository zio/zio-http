package zio.http.h2

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream

import zio.http.h2.H2Frame.{Data, Headers, WindowUpdate}

/**
 * One HTTP/2 request body, pulled one DATA frame at a time.
 *
 * The cursor is confined to the stream's handler virtual thread - the mux
 * single-consumer contract - so a pull is a plain blocking read, not a fiber or
 * a queue. `next()` returns the frame the peer already sent:
 *
 *   - `Data` is flow-control-accounted at the pull (consumer demand), cap
 *     checked before the bytes are handed out, and length checked at the
 *     terminal frame;
 *   - `Headers` is the trailer section: the machine only queues it when it
 *     carries `END_STREAM`, so it ends the body and its names are dropped (as
 *     for buffered bodies);
 *   - `WindowUpdate` is send-side traffic and is ignored;
 *   - a mux error (peer RST, connection close) is terminal and surfaces as the
 *     pull failure.
 *
 * There is no look-ahead thread and no per-chunk fiber: a slow handler simply
 * pulls less often, the per-stream receive window stops the peer, and
 * connection credit keeps siblings alive (see `FlowController.markStreaming`).
 */
private[h2] final class H2RequestBody(
  streamId: Int,
  declaredLength: Option[Long],
  maxBytes: Long,
  flowController: FlowController,
  pullFrame: () => H2Frame,
  reset: H2Error.Code => Unit,
  emitCredit: Boolean => Unit,
  onBodyEnd: () => Unit,
) {
  private var received: Long        = 0L
  private var ended: Boolean        = false
  private var endSignalled: Boolean = false
  private var failure: Throwable    = null

  /** Body bytes handed to the handler so far. */
  def bytesRead: Long = received

  /**
   * True once the peer's END_STREAM (or a terminal failure) closed the body.
   */
  def isEnded: Boolean = ended

  /**
   * Pulls the next non-empty body chunk, or `null` at the end of the body.
   * After a terminal failure every call rethrows it: a desynchronised body is
   * not recoverable by the handler.
   */
  def next(): Chunk[Byte] = {
    if (failure != null) throw failure
    while (!ended) {
      val frame =
        try pullFrame()
        catch {
          case NonFatal(error) => fail(error)
        }
      frame match {
        case data: Data       =>
          val chunk = accept(data)
          if (chunk.nonEmpty) return chunk
        case headers: Headers => acceptTrailers(headers)
        case _: WindowUpdate  => ()
        case other            =>
          fail(new IllegalStateException("Unexpected HTTP/2 frame while streaming request body: " + other))
      }
    }
    null
  }

  /**
   * Best-effort drain for a handler that returned before reading the body (or
   * failed): keep the connection framed exactly like the buffered path without
   * letting a body error mask the handler's outcome.
   */
  def drainQuietly(): Unit =
    try {
      while (next() != null) ()
    } catch {
      case NonFatal(_) => ()
    }

  /** The body as a one-shot `Stream` of bytes for `Body.fromStream`. */
  def toStream: Stream[Nothing, Byte] =
    Stream.fromIterator(new Iterator[Byte] {
      private var chunk: Chunk[Byte] = null
      private var index: Int         = 0
      private var done: Boolean      = false

      def hasNext: Boolean = {
        while (!done && (chunk == null || index >= chunk.length)) {
          val nextChunk = H2RequestBody.this.next()
          if (nextChunk == null) done = true
          else {
            chunk = nextChunk
            index = 0
          }
        }
        !done
      }

      def next(): Byte = {
        if (!hasNext) throw new NoSuchElementException("HTTP/2 request body is exhausted")
        val value = chunk(index)
        index += 1
        value
      }
    })

  private def accept(data: Data): Chunk[Byte] = {
    val padded   = FlowController.paddedLength(data)
    val terminal = data.endStream
    // Consumer demand: this is where the per-stream window is credited. The
    // terminal frame gets no per-stream credit (no WINDOW_UPDATE may follow the
    // peer's END_STREAM); its connection credit was already given at arrival.
    flowController.onStreamingDataPulled(streamId, padded, allowStreamCredit = !terminal)
    emitCredit(!terminal)

    val size = data.data.length.toLong
    // Account BEFORE handing the bytes out: the byte that crosses the cap is
    // never retained, exactly like the buffered path.
    if (received + size > maxBytes) {
      reset(H2Error.Code.FLOW_CONTROL_ERROR)
      fail(H2Transport.RequestBodyTooLarge(streamId, maxBytes))
    }
    received += size
    if (terminal) {
      finish()
      checkLength()
    }
    data.data
  }

  private def acceptTrailers(headers: Headers): Unit =
    if (!headers.endStream) {
      reset(H2Error.Code.PROTOCOL_ERROR)
      fail(new IllegalStateException("HTTP/2 request trailers without END_STREAM on stream " + streamId))
    } else {
      finish()
      checkLength()
    }

  private def checkLength(): Unit =
    declaredLength.foreach { declared =>
      if (declared != received) {
        reset(H2Error.Code.PROTOCOL_ERROR)
        fail(H2Transport.RequestBodyLengthMismatch(streamId, declared, received))
      }
    }

  private def finish(): Unit = {
    ended = true
    if (!endSignalled) {
      endSignalled = true
      onBodyEnd()
    }
  }

  private def fail(error: Throwable): Nothing = {
    finish()
    if (failure == null) failure = error
    throw failure
  }
}
