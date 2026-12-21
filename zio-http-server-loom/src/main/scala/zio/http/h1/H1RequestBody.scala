package zio.http.h1

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk

import zio.http.RequestBodyException

/**
 * One HTTP/1.1 request body, pulled one de-framed chunk at a time.
 *
 * The cursor is confined to the connection's handler virtual thread: a pull is
 * a plain blocking read, not a fiber or a queue. `next()` returns the bytes the
 * peer already sent. When the decoder's buffer holds no complete unit, the
 * cursor reads the socket (`readMore`) and asks the decoder again.
 *
 * Framing legality, the codec retention bound and the effective body limit
 * (connector cap narrowed by any route-level [[zio.http.Route#bodyLimit]]) are
 * enforced before an over-limit chunk is retained or handed to the handler: the
 * connector cap is in `H1MachineSink`, the route limit is passed into the
 * decoder as the remaining pull budget and checked here as well. Each pull and
 * socket read is also bounded by the machine's `demand` (the decoder's
 * `pullBody` slice and the transport's read length).
 *
 * Failures are terminal and one-shot. They are public
 * [[zio.http.RequestBodyException]] values so the transport maps them to the
 * protocol outcome (413 for a limit, 400 for malformed framing, quiet close for
 * a vanished peer) instead of a defect-handler 500.
 */
private[h1] final class H1RequestBody(
  decoder: H1Decoder,
  readMore: Long => Boolean,
  maxBytes: Long,
) {
  private var read: Long         = 0L
  private var ended: Boolean     = false
  private var failure: Throwable = null

  /** True once the framing terminator was reached (or the body failed). */
  def isEnded: Boolean = ended

  /** The terminal failure recorded by this cursor, or `null` when none. */
  def terminalFailure: Throwable = failure

  /**
   * Pulls the next body chunk, or `null` at the end of the body. After a
   * terminal failure every call rethrows it: a desynchronised body is not
   * recoverable by the handler.
   */
  def next(): Chunk[Byte] = {
    if (failure != null) throw failure
    while (!ended) {
      val remainingLimit = math.max(0L, maxBytes - read)
      val demand         = decoder.bodyDemand
      val pullBudget     = if (demand > 0) math.min(remainingLimit, demand.toLong) else remainingLimit
      decoder.pullBody(pullBudget) match {
        case H1Decoder.BodyPull.Data(chunk) =>
          val updated = read + chunk.length.toLong
          if (updated > maxBytes) {
            val error = RequestBodyException.TooLarge(maxBytes)
            failure = error
            ended = true
            throw error
          }
          read = updated
          return chunk
        case H1Decoder.BodyPull.End         =>
          ended = true
        case H1Decoder.BodyPull.NeedMore    =>
          if (!readMore(remainingLimit)) {
            val error = RequestBodyException.Aborted("HTTP/1.1 request body ended before its framing terminator")
            failure = error
            ended = true
            throw error
          }
        case H1Decoder.BodyPull.Failed(err) =>
          val mapped = mapFailure(err)
          failure = mapped
          ended = true
          throw mapped
      }
    }
    null
  }

  /**
   * Best-effort drain for a handler that returned before reading the body (or
   * failed): keep the connection framed exactly like the buffered path. Returns
   * the terminal failure, or `null` when the body ended cleanly.
   */
  def drain(): Throwable =
    try {
      while (next() != null) ()
      null
    } catch {
      case NonFatal(error) => error
    }

  private def mapFailure(error: H1Error): Throwable =
    error match {
      case _: H1Error.BodyTooLarge | _: H1Error.RetentionOverflow =>
        RequestBodyException.TooLarge(maxBytes)
      case other                                                  =>
        RequestBodyException.Malformed(other.message)
    }
}
