package zio.http.body

import zio.blocks.chunk.Chunk

import zio.http.Body

/**
 * The engine seam behind a [[BodyCursor]]: a demand-driven source of request
 * body chunks. One `read` returns one chunk; an empty chunk means the body
 * ended.
 *
 * Implementations are confined to the handler's virtual thread. A failed read
 * throws a [[BodyReadException]] (or its 413 subtype [[BodyLimitExceeded]]);
 * the cursor never converts a failure into a value, because a desynchronised
 * request body is not recoverable by a handler.
 */
trait BodySource {

  /**
   * The next de-framed body chunk, or an empty chunk at the end of the body.
   */
  def read(): Chunk[Byte]
}

object BodySource {

  /** A body that is already complete and empty. */
  val empty: BodySource = new BodySource {
    def read(): Chunk[Byte] = Chunk.empty
  }

  /** A one-shot source over an already materialised chunk. */
  private[http] def fromChunk(chunk: Chunk[Byte]): BodySource = new BodySource {
    private var done = false

    def read(): Chunk[Byte] =
      if (done) Chunk.empty
      else {
        done = true
        chunk
      }
  }

  /**
   * A one-shot source over a pull function whose `null` means end of body.
   * Engines wrap their protocol cursor with this: pulling the source is pulling
   * the wire (or the decoder buffer) on the handler's thread.
   */
  private[http] def fromPull(pull: () => Chunk[Byte]): BodySource = new BodySource {
    def read(): Chunk[Byte] = {
      val chunk = pull()
      if (chunk == null) Chunk.empty else chunk
    }
  }

  /**
   * A source over an already materialised [[Body]]. Materialisation is lazy: a
   * handler that never reads (or discards) pays nothing. Used for routes the
   * engine buffered before dispatch and for engines that do not hand a live
   * source to typed handlers.
   */
  private[http] def fromBody(body: Body): BodySource = new BodySource {
    private var chunk: Chunk[Byte] = null
    private var done               = false

    def read(): Chunk[Byte] =
      if (done) Chunk.empty
      else {
        if (chunk == null) chunk = body.toChunk
        done = true
        chunk
      }
  }
}
