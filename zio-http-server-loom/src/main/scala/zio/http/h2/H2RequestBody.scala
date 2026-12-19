package zio.http.h2

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk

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
      val frame = pull()
      frame match {
        case data: Data       =>
          val padded   = FlowController.paddedLength(data)
          val terminal = data.endStream
          // Consumer demand: this is where the per-stream window is credited.
          // The terminal frame gets no per-stream credit (no WINDOW_UPDATE may
          // follow the peer's END_STREAM); its connection credit was already
          // given at arrival.
          flowController.onStreamingDataPulled(streamId, padded, allowStreamCredit = !terminal)
          credit(!terminal)
          acceptData(data)
          if (terminal) {
            finish()
            checkLength()
          }
          if (data.data.nonEmpty) return data.data
        case headers: Headers => acceptTrailers(headers)
        case _: WindowUpdate  => ()
        case other            =>
          protocolFailure("Unexpected HTTP/2 frame while streaming request body: " + other)
      }
    }
    null
  }

  /**
   * Prefetch path: drains the body into one `Chunk` under the same validation
   * rules as [[next]], emitting at most one stream/connection WINDOW_UPDATE per
   * dequeue batch (the frame that unblocked the read plus every frame already
   * queued behind it).
   */
  def readAll(pollFrame: () => H2Frame): Chunk[Byte] = {
    val builder = Chunk.newBuilder[Byte]
    var done    = false

    while (!done) {
      var frame    = pull()
      var terminal = false
      var more     = true
      while (more && !done) {
        frame match {
          case data: Data       =>
            flowController.onDataDequeued(streamId, FlowController.paddedLength(data))
            acceptData(data)
            builder ++= data.data
            if (data.endStream) {
              done = true
              terminal = true
              finish()
              checkLength()
            }
          case headers: Headers =>
            acceptTrailers(headers)
            done = true
            terminal = true
          case _: WindowUpdate  => ()
          case other            =>
            protocolFailure("Unexpected HTTP/2 frame while reading request body: " + other)
        }
        if (!done) {
          frame = poll(pollFrame)
          more = frame != null
        } else more = false
      }
      credit(!terminal)
    }
    builder.result()
  }

  private def pull(): H2Frame =
    try pullFrame()
    catch {
      case NonFatal(error) => fail(H2Transport.asBodyFailure(error))
    }

  private def poll(pollFrame: () => H2Frame): H2Frame =
    try pollFrame()
    catch {
      case NonFatal(error) => fail(H2Transport.asBodyFailure(error))
    }

  private def credit(allowStreamCredit: Boolean): Unit =
    try emitCredit(allowStreamCredit)
    catch {
      case NonFatal(error) => fail(H2Transport.asBodyFailure(error))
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
