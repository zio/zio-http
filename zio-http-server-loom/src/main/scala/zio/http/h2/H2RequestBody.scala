package zio.http.h2

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk

import zio.blocks.mux.MuxEmpty

import zio.http.RequestBodyException
import zio.http.h2.H2Frame.{Data, Headers, WindowUpdate}

/**
 * One HTTP/2 request body reader shared by the streaming and prefetch paths.
 *
 * The cursor is confined to the stream's handler virtual thread - the mux
 * single-consumer contract - so a pull is a plain blocking read, not a fiber or
 * a queue. `next()` serves the live streaming contract while `readAll` drives
 * the prefetch path with the same cap, declared-length, trailer and reset
 * rules; only the credit shape differs (consumer-paced per frame for streaming,
 * one batch per dequeue for prefetch).
 *
 * `next()` returns frames as they arrive:
 *
 *   - `Data` is flow-control-accounted at the pull (consumer demand), cap
 *     checked before the bytes are handed out, and length checked at the
 *     terminal frame;
 *   - `Headers` is the trailer section: it must carry `END_STREAM`, ends the
 *     body, and its names are dropped (as for buffered bodies);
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
  declaredLength: Long,
  maxBytes: Long,
  flowController: FlowController,
  pullFrame: () => H2Frame,
  pollNext: () => H2Frame | MuxEmpty,
  reset: H2Error.Code => Unit,
  emitCredit: Boolean => Unit,
  onBodyEnd: () => Unit,
) {
  private var received: Long        = 0L
  private var ended: Boolean        = false
  private var endSignalled: Boolean = false
  private var failure: Throwable    = null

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
      val chunk = handleFrame(pull(), streaming = true)
      if ((chunk ne null) && chunk.nonEmpty) return chunk
    }
    null
  }

  /**
   * Prefetch path: drains the body into one `Chunk` under the same validation
   * rules as [[next]], emitting at most one stream/connection WINDOW_UPDATE per
   * dequeue batch (the frame that unblocked the read plus every frame already
   * queued behind it).
   */
  def readAll(): Chunk[Byte] = {
    var buffer = new Array[Byte](0)
    var used   = 0

    def append(chunk: Chunk[Byte]): Unit = {
      val length = chunk.length
      val needed = math.addExact(used, length)
      if (needed > buffer.length) {
        // Geometric growth keeps total copying O(body bytes) rather than
        // reallocating the whole accumulated prefix per DATA frame.
        val capacity = math.max(needed.toLong, buffer.length.toLong * 2L).min(Int.MaxValue.toLong).toInt
        val grown    = new Array[Byte](capacity)
        System.arraycopy(buffer, 0, grown, 0, used)
        buffer = grown
      }
      chunk.copyToArray(buffer, used, length)
      used = needed
    }

    while (!ended) {
      var frame = pull()
      var more  = true
      while (!ended && more) {
        val chunk = handleFrame(frame, streaming = false)
        if (chunk ne null) append(chunk)
        if (!ended)
          poll() match {
            case MuxEmpty      => more = false
            case next: H2Frame => frame = next
          }
        else more = false
      }
      // A batch that carries the terminal frame emits connection credit only.
      credit(!ended)
    }
    if (used == 0) Chunk.empty
    else if (used == buffer.length) Chunk.fromArray(buffer)
    else Chunk.fromArray(java.util.Arrays.copyOf(buffer, used))
  }

  /**
   * One shared frame transition for both drivers; only the credit hook differs
   * (consumer-paced pull credit vs prefetch dequeue credit).
   */
  private def handleFrame(frame: H2Frame, streaming: Boolean): Chunk[Byte] =
    frame match {
      case data: Data       =>
        val padded   = FlowController.paddedLength(data)
        val terminal = data.endStream
        // Validate/account before retention and before any credit emission for
        // a crossing frame.
        acceptData(data)
        if (streaming) {
          // Consumer demand: this is where the per-stream window is credited.
          // The terminal frame gets no per-stream credit (no WINDOW_UPDATE may
          // follow the peer's END_STREAM); its connection credit was already
          // given at arrival.
          flowController.onStreamingDataPulled(streamId, padded, allowStreamCredit = !terminal)
          credit(!terminal)
        } else flowController.onDataDequeued(streamId, padded)
        if (terminal) {
          finish()
          checkLength()
        }
        data.data
      case headers: Headers =>
        acceptTrailers(headers)
        null
      case _: WindowUpdate  => null
      case other            =>
        val context = if (streaming) "while streaming request body: " else "while reading request body: "
        protocolFailure("Unexpected HTTP/2 frame " + context + other)
    }

  private def frameFrom(fetch: () => H2Frame): H2Frame =
    try fetch()
    catch {
      case NonFatal(error) => fail(H2RequestBody.asBodyFailure(error))
    }

  private def pull(): H2Frame = frameFrom(pullFrame)

  private def poll(): H2Frame | MuxEmpty =
    try pollNext()
    catch {
      case NonFatal(error) => fail(H2RequestBody.asBodyFailure(error))
    }

  private def credit(allowStreamCredit: Boolean): Unit =
    try emitCredit(allowStreamCredit)
    catch {
      case NonFatal(error) => fail(H2RequestBody.asBodyFailure(error))
    }

  /** Validates and accounts a DATA payload before its bytes are retained. */
  private def acceptData(data: Data): Unit = {
    val size = data.data.length.toLong
    if (received + size > maxBytes) {
      reset(H2Error.Code.FLOW_CONTROL_ERROR)
      fail(RequestBodyException.TooLarge(maxBytes))
    }
    received += size
  }

  private def acceptTrailers(headers: Headers): Unit =
    if (!headers.endStream) {
      reset(H2Error.Code.PROTOCOL_ERROR)
      fail(RequestBodyException.Malformed("HTTP/2 request trailers without END_STREAM on stream " + streamId))
    } else {
      finish()
      checkLength()
    }

  private def checkLength(): Unit =
    if (declaredLength != Long.MinValue && declaredLength != received) {
      reset(H2Error.Code.PROTOCOL_ERROR)
      fail(
        RequestBodyException.Malformed(
          "HTTP/2 request body on stream " + streamId + " declared content-length " + declaredLength +
            " but received " + received + " bytes",
        ),
      )
    }

  private def protocolFailure(detail: String): Nothing = {
    reset(H2Error.Code.PROTOCOL_ERROR)
    fail(RequestBodyException.Malformed(detail))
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

private[h2] object H2RequestBody {

  /**
   * Wraps a mux/receive failure raised while the handler is pulling a streamed
   * body so it crosses dispatch as an engine-level body failure, not a defect.
   */
  def asBodyFailure(error: Throwable): RequestBodyException =
    error match {
      case failure: RequestBodyException => failure
      case other                         =>
        RequestBodyException.Aborted(
          "HTTP/2 request body read failed: " + Option(other.getMessage).getOrElse(other.getClass.getSimpleName),
        )
    }
}
