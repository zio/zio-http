package zio.http.body

import java.nio.charset.StandardCharsets

import zio.blocks.chunk.Chunk

import zio.http.Response

/**
 * One pull of a request body: a chunk of bytes, or the end of the body.
 *
 * There is deliberately no failure case: a body that cannot be read (truncated
 * framing, reset connection, a limit crossing) is terminal, so it is thrown as
 * a [[BodyReadException]] (413 as [[BodyLimitExceeded]]) rather than returned
 * as a value the handler could ignore. The typed handler adapter maps those
 * exceptions to responses; an engine that owns the request maps them to its
 * protocol's terminal answer.
 */
sealed trait Read extends Product with Serializable

object Read {
  final case class Data(bytes: Chunk[Byte]) extends Read
  case object End                           extends Read
}

/**
 * A one-shot, demand-driven request body handle. One `next()` is one pull of
 * the wire (or of the engine's already-decoded buffer); the handler's virtual
 * thread parks inside it until the next chunk exists.
 *
 * The cursor is not re-runnable: after `End`, a failure, or a terminal consumer
 * (`readAll`, `text`, `drain`) any further pull throws `IllegalStateException`.
 * Body bodies on buffered routes are already materialised, so a cursor over
 * them is still one-shot by contract even though reading it cannot block.
 */
final class BodyCursor private[http] (source: BodySource) {

  private var readBytes: Long   = 0L
  private var finished: Boolean = false

  /** Body bytes pulled through this cursor so far. */
  def bytesRead: Long = readBytes

  /** True once [[Read.End]] was returned (or a terminal consumer ran). */
  def isEnded: Boolean = finished

  /**
   * Pulls the next chunk, or [[Read.End]]. Throws [[BodyReadException]] when
   * the body cannot be read any further.
   */
  def next(): Read = {
    requireOpen()
    val chunk = source.read()
    if (chunk.isEmpty) {
      finished = true
      Read.End
    } else {
      readBytes += chunk.length.toLong
      Read.Data(chunk)
    }
  }

  /**
   * Reads the whole body, returning the terminal token and the bytes. The
   * handler answers with `drained.respond(response)`.
   */
  def readAll(): (Drained, Chunk[Byte]) = {
    val builder = Chunk.newBuilder[Byte]
    pullRemaining(builder)
    (new Drained(readBytes), builder.result())
  }

  /**
   * Reads the whole body as UTF-8 text. Fails with [[BodyLimitExceeded]] as
   * soon as the body exceeds `limit` bytes, so a handler can bound a body it
   * accepts without materialising an unbounded payload.
   */
  def text(limit: Int): (Drained, String) = {
    require(limit >= 0, "body text limit must be non-negative")
    val builder = Chunk.newBuilder[Byte]
    pullRemaining(builder, limit)
    val bytes   = builder.result()
    (new Drained(readBytes), new String(bytes.toArray, StandardCharsets.UTF_8))
  }

  /**
   * Consumes and discards the rest of the body, keeping the connection framed.
   * The engine also drains an unread remainder after the handler returns; this
   * is the explicit form for a handler that wants to read to the end and
   * answer.
   */
  def drain(): Drained = {
    if (!finished) pullRemaining(Chunk.newBuilder[Byte])
    new Drained(readBytes)
  }

  private def pullRemaining(builder: scala.collection.mutable.Builder[Byte, Chunk[Byte]]): Unit = {
    var running = !finished
    while (running) {
      next() match {
        case Read.Data(bytes) => builder ++= bytes
        case Read.End         => running = false
      }
    }
  }

  private def pullRemaining(
    builder: scala.collection.mutable.Builder[Byte, Chunk[Byte]],
    limit: Int,
  ): Unit = {
    var running = !finished
    while (running) {
      next() match {
        case Read.Data(bytes) =>
          if (readBytes > limit.toLong) throw new BodyLimitExceeded(limit.toLong)
          builder ++= bytes
        case Read.End         => running = false
      }
    }
  }

  private def requireOpen(): Unit =
    if (finished) throw new IllegalStateException("This request body cursor is exhausted; a body is one-shot")
}

/**
 * A request body read that failed. Engines and the typed handler adapter map it
 * to a terminal response; a handler cannot resume a desynchronised body.
 */
class BodyReadException(message: String, cause: Throwable = null) extends RuntimeException(message, cause)

/**
 * A request body crossed a limit the handler (or route) set. Mapped to `413
 * Payload Too Large` by the typed handler adapter.
 */
class BodyLimitExceeded(val limit: Long)
    extends BodyReadException("Request body exceeds the limit of " + limit + " bytes")

object BodyReadException {

  /** The response a typed handler adapter returns for a body read failure. */
  private[http] def toResponse(failure: BodyReadException): Response =
    failure match {
      case limit: BodyLimitExceeded =>
        Response.text(zio.http.Status.PayloadTooLarge, "Request body exceeds " + limit.limit + " bytes")
      case other                    =>
        Response.text(zio.http.Status.BadRequest, Option(other.getMessage).getOrElse("Malformed request body"))
    }
}
