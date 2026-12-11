package zio.http.h1

import java.io.IOException

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream

import zio.http.EngineDispatch

/**
 * One HTTP/1.1 request body, pulled one de-framed chunk at a time.
 *
 * The cursor is confined to the connection's handler virtual thread: a pull is
 * a plain blocking read, not a fiber or a queue. `next()` returns the bytes the
 * peer already sent. When the decoder's buffer holds no complete unit, the
 * cursor reads the socket (`readMore`) and asks the decoder again.
 *
 * Framing legality, the codec retention bound and the connector body cap are
 * enforced by the decoder/`H1MachineSink` exactly as on the buffered path; the
 * optional `maxBytes` is this route's own streaming limit, checked per chunk
 * before the bytes are handed to the handler.
 *
 * Failures are terminal and one-shot, and are represented by exception types
 * that the transport maps to the same statuses the buffered path uses (413 for
 * a body over a limit, 400 for malformed framing). A client disconnect is
 * [[H1RequestBody.Aborted]] and closes the connection without an error
 * response.
 */
private[h1] final class H1RequestBody(
  decoder: H1Decoder,
  readMore: () => Boolean,
  maxBytes: Long,
) {
  private var read: Long         = 0L
  private var ended: Boolean     = false
  private var failure: Throwable = null

  /** Body bytes handed to the handler so far. */
  def bytesRead: Long = read

  /** True once the framing terminator was reached (or the body failed). */
  def isEnded: Boolean = ended

  /**
   * Pulls the next body chunk, or `null` at the end of the body. After a
   * terminal failure every call rethrows it: a desynchronised body is not
   * recoverable by the handler.
   */
  def next(): Chunk[Byte] = {
    if (failure != null) throw failure
    while (!ended) {
      decoder.pullBody() match {
        case H1Decoder.BodyPull.Data(chunk) =>
          read += chunk.length.toLong
          if (read > maxBytes) {
            val error = new H1RequestBody.LimitExceeded(
              "HTTP/1.1 request body exceeded the route streaming limit of " + maxBytes + " bytes",
            )
            failure = error
            ended = true
            throw error
          }
          return chunk
        case H1Decoder.BodyPull.End         =>
          ended = true
        case H1Decoder.BodyPull.NeedMore    =>
          if (!readMore()) {
            val error = new H1RequestBody.Aborted("HTTP/1.1 request body ended before its framing terminator")
            failure = error
            ended = true
            throw error
          }
        case H1Decoder.BodyPull.Failed(err) =>
          val mapped = H1RequestBody.mapFailure(err)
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

  /** The body as a one-shot `Stream` of bytes for `Body.fromStream`. */
  def toStream: Stream[Nothing, Byte] =
    Stream.fromIterator(new Iterator[Byte] {
      private var chunk: Chunk[Byte] = null
      private var index: Int         = 0
      private var done: Boolean      = false

      def hasNext: Boolean = {
        while (!done && (chunk == null || index >= chunk.length)) {
          val nextChunk = H1RequestBody.this.next()
          if (nextChunk == null) done = true
          else {
            chunk = nextChunk
            index = 0
          }
        }
        !done
      }

      def next(): Byte = {
        if (!hasNext) throw new NoSuchElementException("HTTP/1.1 request body is exhausted")
        val value = chunk(index)
        index += 1
        value
      }
    })
}

private[h1] object H1RequestBody {

  /** A request body crossed a body limit (route streaming limit or the cap). */
  final class LimitExceeded(message: String) extends IOException(message) with EngineDispatch.BodyReadFailure

  /** The body framing was invalid (the decoder is poisoned). */
  final class Malformed(val error: H1Error)
      extends IOException("HTTP/1.1 request body is malformed: " + error.message)
      with EngineDispatch.BodyReadFailure

  /** The peer disconnected (or the connection closed) before the body ended. */
  final class Aborted(reason: String) extends IOException(reason) with EngineDispatch.BodyReadFailure

  private[h1] def mapFailure(error: H1Error): Throwable =
    error match {
      case tooLarge: H1Error.BodyTooLarge =>
        new LimitExceeded("HTTP/1.1 request body exceeded the body cap: " + tooLarge.message)
      case other                          => new Malformed(other)
    }
}
