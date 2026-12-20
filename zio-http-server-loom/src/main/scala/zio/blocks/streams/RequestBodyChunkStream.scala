package zio.blocks.streams

import java.util.ArrayList

import java.util.concurrent.atomic.AtomicBoolean

import zio.blocks.async.Async
import zio.blocks.chunk.Chunk
import zio.blocks.streams.internal.{AsyncInterpreter, SyncInterpreter}
import zio.blocks.streams.io.Reader

/**
 * Internal one-shot byte stream for a request body, in the streams package so
 * it can implement the stream interpreter hooks that are private to
 * `zio.blocks.streams`.
 *
 * Why this exists instead of `Stream.fromIterator[Byte]` or a stock reader:
 *   - eager aggregation (`Chunk` collection) reads whole chunks directly and
 *     assembles one `Chunk` with at most one array copy, instead of folding
 *     byte-by-byte through the async machinery;
 *   - streaming reads are on the unboxed `Byte` lane (`readByte`/`readBytes`)
 *     so `runForeach`, `chunked`, etc. do not box each byte;
 *   - the stream carries the declared body length (`knownLength`) uniformly,
 *     whether the bytes were prefetched or will come from the wire;
 *   - it is strictly one-shot: the first consumer (stream run or eager
 *     `runCollect`) claims it; later reads see end-of-stream, matching live
 *     request-body semantics.
 *
 * `pull` returns the next non-empty chunk, or `null`/empty at end of body. A
 * failure from `pull` (cap, malformed framing, aborted peer) propagates as an
 * exception; `EngineDispatch` rethrows the public `RequestBodyException`
 * unchanged and the transport maps it to the protocol outcome.
 */
private[zio] final class RequestBodyChunkStream(
  pull: () => Chunk[Byte],
  declaredLength: Option[Long],
) extends Stream[Nothing, Byte] {

  private val claimed = new AtomicBoolean(false)

  private def claim(): Boolean = claimed.compareAndSet(false, true)

  override def knownLength: Option[Long] = declaredLength

  /**
   * Known length for response framing when this body is forwarded as a
   * response: once any consumer claimed this one-shot stream, a later consumer
   * sees an empty stream, so the framing length is zero rather than the
   * original declaration.
   */
  private[zio] def framedLength: Option[Long] =
    if (claimed.get()) declaredLength.map(_ => 0L) else declaredLength

  def render: String = "RequestBodyChunkStream"

  /** Collects chunks directly into one Chunk; zero-copy for a single chunk. */
  private def collectChunks(): Chunk[Byte] = {
    if (!claim()) return Chunk.empty
    var first: Chunk[Byte]           = null
    var list: ArrayList[Chunk[Byte]] = null
    var total                        = 0L
    var count                        = 0
    var chunk                        = pull()
    while (chunk != null && !chunk.isEmpty) {
      if (count == 0) first = chunk
      else {
        if (list == null) {
          list = new ArrayList[Chunk[Byte]](4)
          list.add(first)
        }
        list.add(chunk)
      }
      total += chunk.length.toLong
      count += 1
      chunk = pull()
    }
    if (count == 0) Chunk.empty
    else if (count == 1) first
    else {
      if (total > Int.MaxValue)
        throw zio.http.RequestBodyException.Malformed("request body too large to materialize")
      val array  = new Array[Byte](total.toInt)
      var offset = 0
      var i      = 0
      while (i < count) {
        val c = list.get(i)
        val n = c.length
        c.copyToArray(array, offset, n)
        offset += n
        i += 1
      }
      Chunk.fromArray(array)
    }
  }

  override def runCollectAsync: Async[Either[Nothing, Chunk[Byte]]] =
    Async.deferCancelable(() => Right(collectChunks()), () => ())

  override def runCollect: Either[Nothing, Chunk[Byte]] =
    Right(collectChunks())

  override private[streams] def elementRepresentation: ElementRepresentation =
    ElementRepresentation.Known(JvmType.Byte)

  override private[streams] def compile(depth: Int, bufferSize: Int): Reader[Byte] =
    newReader()

  override private[streams] def compileBlocking(bufferSize: Int): Reader.SyncReader[Byte] =
    newReader()

  override private[streams] def compileInterpreter(pipeline: SyncInterpreter): Unit = {
    val reader = newReader()
    try {
      pipeline.ensureMaterializationCurrent()
      pipeline.appendRead(reader)
    } catch {
      case cause: Throwable =>
        pipeline.closeRejectedOwner(reader, cause)
        throw cause
    }
  }

  override private[streams] def materializeAsync(pipeline: AsyncInterpreter): Stream[?, ?] = {
    pipeline.deferReaderRoot(() => newReader())
    null
  }

  private def newReader(): Reader.SyncReader[Byte] = new ChunkReader

  private final class ChunkReader extends Reader.SyncReader[Byte] {
    override def jvmType: JvmType = JvmType.Byte

    private var chunk: Chunk[Byte] = null
    private var index: Int         = 0
    private var ended: Boolean     = false
    private var started: Boolean   = false

    override def isClosed: Boolean   = ended
    override def readable(): Boolean = !ended

    override private[streams] def tryReadable: Reader.Availability =
      if (ended) Reader.Unavailable
      else if (chunk != null && index < chunk.length) Reader.Available
      else Reader.Unknown

    private def fill(): Boolean = {
      if (chunk != null && index < chunk.length) true
      else if (ended) false
      else {
        if (!started) {
          started = true
          if (!claim()) {
            ended = true
            return false
          }
        }
        var next = pull()
        while (next != null && next.isEmpty) next = pull()
        if (next == null) {
          ended = true
          chunk = null
          false
        } else {
          chunk = next
          index = 0
          true
        }
      }
    }

    override def read[A1 >: Byte](sentinel: A1): A1 =
      if (fill()) {
        val value = chunk.byte(index)
        index += 1
        java.lang.Byte.valueOf(value).asInstanceOf[A1]
      } else sentinel

    override def readByte(): Int =
      if (fill()) {
        val value = chunk.byte(index)
        index += 1
        value.toInt & 0xff
      } else -1

    override def readBytes(buf: Array[Byte], offset: Int, len: Int)(implicit ev: Byte <:< Byte): Int = {
      if (buf == null) throw new NullPointerException("buf")
      if (offset < 0 || len < 0 || offset > buf.length - len)
        throw new IndexOutOfBoundsException("offset=" + offset + " len=" + len + " capacity=" + buf.length)
      if (len == 0) return 0
      if (!fill()) return -1
      var written = 0
      var more    = true
      while (more && written < len) {
        val available = chunk.length - index
        val take      = math.min(available, len - written)
        if (take > 0) {
          var i = 0
          while (i < take) {
            buf(offset + written + i) = chunk.byte(index + i)
            i += 1
          }
          index += take
          written += take
        }
        if (written < len) more = fill()
      }
      written
    }

    override def close(): Unit = {
      ended = true
      chunk = null
    }
  }
}
