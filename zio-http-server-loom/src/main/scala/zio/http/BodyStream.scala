package zio.http

import zio.blocks.chunk.Chunk
import zio.blocks.streams.RequestBodyChunkStream

/**
 * Builds the handler-visible [[Body]] over a chunk source.
 *
 * There is one body contract whether bytes were prefetched or will be pulled
 * from the wire:
 *   - eager reads (`toChunk`/`toArray`/`text`) assemble chunks directly into a
 *     single `Chunk` (single-chunk bodies are zero-copy) and are capped by the
 *     transport cursor;
 *   - streaming reads are chunk-backed on the unboxed `Byte` lane;
 *   - `length` is the declared/expected length when the head declared one, and
 *     absent for chunked/unknown bodies;
 *   - reading is one-shot: the first consumer claims the body, later reads see
 *     the end of the stream.
 */
private[http] object BodyStream {

  def fromChunks(pull: () => Chunk[Byte], declaredLength: Option[Long]): Body =
    Body.fromStream(new RequestBodyChunkStream(pull, declaredLength))

  /** A prefetched body that yields its already-read chunk once. */
  def prefetched(chunk: Chunk[Byte]): Body = {
    var served = false
    fromChunks(
      () => {
        if (served) null
        else {
          served = true
          chunk
        }
      },
      Some(chunk.length.toLong),
    )
  }

  /** A live body over a transport cursor (`null` marks the end of the body). */
  def streamed(next: () => Chunk[Byte], declaredLength: Option[Long]): Body =
    fromChunks(next, declaredLength)

  /** An empty body that still reports a declared zero length (CL: 0). */
  def emptyDeclared(length: Long): Body =
    fromChunks(() => null, Some(length))
}
