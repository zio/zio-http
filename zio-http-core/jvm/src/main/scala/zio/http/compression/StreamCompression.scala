/*
 * Copyright 2026 the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package zio.http.compression

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.scope.Scope
import zio.blocks.streams.{JvmType, Stream}
import zio.blocks.streams.io.Reader
import zio.http.{Coding, CompressionAlgorithm}

/**
 * JVM streaming adapter over the portable codec stages.
 *
 * A custom pull `Reader.SyncReader[Byte]` pulls upstream chunks on demand,
 * feeds the codec chain, and serves produced bytes from a reusable chunk
 * buffer. This keeps both blocking and async terminals on a direct sync-reader
 * path (only one chunk is buffered per stage) and avoids `Stream.flatMap`,
 * whose byte-lane async expansion is prohibitively expensive.
 */
private[http] object StreamCompression {

  def encode(
    backend: CompressionBackend,
    algorithm: CompressionAlgorithm,
    input: Stream[Nothing, Byte],
  ): Stream[Nothing, Byte] =
    Stream.fromReader[Nothing, Byte](new EncodeReader(backend, algorithm, input))

  def decode(
    backend: CompressionBackend,
    wireCodings: Chunk[Coding],
    zstdWindowLogMax: Int,
    cap: Long,
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
    input: Stream[Nothing, Byte],
  ): Stream[Nothing, Byte] =
    if (wireCodings.isEmpty) input
    else
      Stream.fromReader[Nothing, Byte](
        new DecodeReader(backend, wireCodings, zstdWindowLogMax, cap, onTooLarge, onMalformed, input),
      )

  private final class EncodeReader(
    backend: CompressionBackend,
    algorithm: CompressionAlgorithm,
    input: Stream[Nothing, Byte],
  ) extends Reader.SyncReader[Byte] {
    private val opened               = Scope.global.open()
    private val upstream             =
      try open(input, opened.scope)
      catch {
        case t: Throwable =>
          closeScope(opened)
          throw t
      }
    private val chain                =
      try new EncoderChain(CompressionEngine.encoderStage(backend, algorithm))
      catch {
        case t: Throwable =>
          closeReader(upstream)
          closeScope(opened)
          throw t
      }
    private var pending: Chunk[Byte] = Chunk.empty
    private var pos                  = 0
    private var eof                  = false
    private var closed               = false

    override def jvmType: JvmType = JvmType.Byte

    private def refill(): Boolean = {
      while (pos >= pending.length && !eof) {
        val chunk = upstream.readN[Byte](CompressionEngine.InputChunkSize)
        if (chunk.isEmpty) {
          eof = true
          pending = chain.finish()
          pos = 0
        } else {
          pending = chain.feed(chunk.toArray[Byte])
          pos = 0
        }
      }
      pos < pending.length
    }

    def read[A >: Byte](sentinel: A): A =
      if (refill()) {
        val value = pending(pos)
        pos += 1
        value.asInstanceOf[A]
      } else sentinel

    override def readByte(): Int =
      if (refill()) {
        val value = pending(pos) & 0xff
        pos += 1
        value
      } else -1

    override def readN[A >: Byte](n: Int): Chunk[A] =
      if (n <= 0 || !refill()) Chunk.empty
      else {
        val take  = math.min(n, pending.length - pos)
        val chunk = pending.slice(pos, pos + take)
        pos += take
        chunk.asInstanceOf[Chunk[A]]
      }

    def isClosed: Boolean = closed || (eof && pos >= pending.length)

    def close(): Unit =
      if (!closed) {
        closed = true
        try chain.close()
        finally closeScope(opened)
      }
  }

  private final class DecodeReader(
    backend: CompressionBackend,
    wireCodings: Chunk[Coding],
    zstdWindowLogMax: Int,
    cap: Long,
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
    input: Stream[Nothing, Byte],
  ) extends Reader.SyncReader[Byte] {
    private val opened               = Scope.global.open()
    private val upstream             =
      try open(input, opened.scope)
      catch {
        case t: Throwable =>
          closeScope(opened)
          throw t
      }
    private val stages               =
      try CompressionEngine.decoderStages(backend, wireCodings, zstdWindowLogMax)
      catch {
        case t: Throwable =>
          closeReader(upstream)
          closeScope(opened)
          throw t
      }
    private val sink                 = new ChunkAccumulatingSink(CompressionEngine.OutputChunkSize)
    private val chain                = new DecoderChain(stages, sink, cap, onTooLarge)
    private var pending: Chunk[Byte] = Chunk.empty
    private var pos                  = 0
    private var eof                  = false
    private var closed               = false

    override def jvmType: JvmType = JvmType.Byte

    private def refill(): Boolean = {
      while (pos >= pending.length && !eof) {
        val chunk = upstream.readN[Byte](CompressionEngine.InputChunkSize)
        if (chunk.isEmpty) {
          eof = true
          sink.begin()
          try {
            chain.finish()
            pending = sink.end()
          } catch {
            case e: CompressionFormatException => throw onMalformed(e.detail)
          }
          pos = 0
        } else {
          sink.begin()
          try {
            chain.feed(chunk.toArray[Byte], 0, chunk.length)
            pending = sink.end()
          } catch {
            case e: CompressionFormatException => throw onMalformed(e.detail)
          }
          pos = 0
        }
      }
      pos < pending.length
    }

    def read[A >: Byte](sentinel: A): A =
      if (refill()) {
        val value = pending(pos)
        pos += 1
        value.asInstanceOf[A]
      } else sentinel

    override def readByte(): Int =
      if (refill()) {
        val value = pending(pos) & 0xff
        pos += 1
        value
      } else -1

    override def readN[A >: Byte](n: Int): Chunk[A] =
      if (n <= 0 || !refill()) Chunk.empty
      else {
        val take  = math.min(n, pending.length - pos)
        val chunk = pending.slice(pos, pos + take)
        pos += take
        chunk.asInstanceOf[Chunk[A]]
      }

    def isClosed: Boolean = closed || (eof && pos >= pending.length)

    def close(): Unit =
      if (!closed) {
        closed = true
        try chain.close()
        finally closeScope(opened)
      }
  }

  private def open(input: Stream[Nothing, Byte], scope: Scope): Reader.SyncReader[Byte] = {
    implicit val implicitScope: Scope = scope
    input.start.asInstanceOf[Reader.SyncReader[Byte]]
  }

  private def closeReader(reader: Reader.SyncReader[Byte]): Unit =
    try reader.close()
    catch {
      case NonFatal(_) => ()
    }

  private def closeScope(opened: Scope.OpenScope): Unit =
    try {
      opened.close().orThrow()
      ()
    } catch {
      case NonFatal(_) => ()
    }
}
