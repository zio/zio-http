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
package zio.http.benchmarks

import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

import scala.compiletime.uninitialized

import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream
import zio.blocks.streams.io.Reader

import zio.http.h1.{H1Header, H1Headers, H1ResponseWriter, WriteBuffer}

/**
 * Chunked-response write-path benchmark: `write`/`flush` call counts and cost
 * per response for the per-frame writer versus the staged [[WriteBuffer]]
 * writer.
 *
 * `perFrame` reproduces the pre-batching transport shape: one `write` + `flush`
 * for the head, then `write(size)`, `write(payload)`, `write('\r')`,
 * `write('\n')`, `flush()` per chunk, then the terminal chunk. `batched` runs
 * the production [[H1ResponseWriter.writeChunkedBody]] over the same chunk
 * sequence, which stages frames and flushes at a delivery boundary or at
 * [[H1ResponseWriter.FlushThreshold]].
 *
 * The body source yields one stored piece per pull and caps each pull at
 * [[H1ResponseWriter.StreamChunkSize]], so the chunk sequence is the same in
 * both arms (a stored piece larger than 16 KB becomes several wire chunks — the
 * transport never writes a larger chunk either). The output stream only counts
 * and checksums bytes: no buffering, no allocation, so the benchmark measures
 * the writer, not a copy.
 *
 * Do not run in CI: the numbers are informational (`-prof gc` for allocation).
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
class H1WriteBatchBenchmark {

  @Param(Array("perFrame", "batched"))
  var writer: String = uninitialized

  @Param(Array("small", "1MB"))
  var payload: String = uninitialized

  @Param(Array("1", "16"))
  var chunks: Int = uninitialized

  private var pieces: Array[Array[Byte]]                   = uninitialized
  private var head: Array[Byte]                            = uninitialized
  private var writeBuffer: WriteBuffer                     = uninitialized
  private var output: H1WriteBatchBenchmark.CountingOutput = uninitialized

  @Setup(Level.Trial)
  def setup(): Unit = {
    val totalSize =
      if (payload == "1MB") 1024 * 1024
      else 64
    val pieceSize = math.max(1, totalSize / chunks)
    pieces = Array.tabulate(chunks) { index =>
      val bytes = new Array[Byte](pieceSize)
      java.util.Arrays.fill(bytes, (index & 0x7f).toByte)
      bytes
    }
    head = H1ResponseWriter.responseHead(
      200,
      "OK",
      H1Headers(List(H1Header("Content-Type", "application/octet-stream"))),
    )
    writeBuffer = new WriteBuffer()
    output = new H1WriteBatchBenchmark.CountingOutput()
  }

  @Benchmark
  def writeChunkedResponse(bh: Blackhole): Unit = {
    output.reset()
    if (writer == "perFrame") writePerFrame(output)
    else
      H1ResponseWriter.writeChunkedBody(
        output,
        writeBuffer,
        head,
        Stream.fromReader[Nothing, Byte](new H1WriteBatchBenchmark.PieceReader(pieces): Reader[Byte]),
      )
    // Force the counters and the byte checksum into the result so nothing is
    // eliminated, and keep them out of the measured loop's own bookkeeping.
    bh.consume(output.writeCalls)
    bh.consume(output.flushCalls)
    bh.consume(output.checksum)
  }

  private def writePerFrame(out: OutputStream): Unit = {
    out.write(head)
    out.flush()
    val reader = new H1WriteBatchBenchmark.PieceReader(pieces)
    var chunk  = reader.readN[Byte](H1ResponseWriter.StreamChunkSize)
    while (chunk.nonEmpty) {
      val sizeLine = Integer.toHexString(chunk.length).toUpperCase(Locale.ROOT) + "\r\n"
      out.write(sizeLine.getBytes(StandardCharsets.US_ASCII))
      out.write(chunk.toArray)
      out.write('\r')
      out.write('\n')
      out.flush()
      chunk = reader.readN[Byte](H1ResponseWriter.StreamChunkSize)
    }
    out.write(H1WriteBatchBenchmark.TerminalChunk)
    out.flush()
  }
}

object H1WriteBatchBenchmark {

  private val TerminalChunk: Array[Byte] = "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

  /**
   * Counts calls and bytes, keeping a checksum so the JIT cannot drop writes.
   * Allocation-free: no capture buffer, no per-write array.
   */
  final class CountingOutput extends OutputStream {
    var writeCalls: Long = 0L
    var flushCalls: Long = 0L
    var checksum: Long   = 0L

    def reset(): Unit = {
      writeCalls = 0L
      flushCalls = 0L
      checksum = 0L
    }

    override def write(b: Int): Unit = {
      writeCalls += 1L
      checksum = checksum * 31L + b.toLong
    }

    override def write(src: Array[Byte], offset: Int, length: Int): Unit = {
      writeCalls += 1L
      checksum = checksum * 31L + length.toLong + (if (length > 0) src(offset).toLong else 0L)
    }

    override def flush(): Unit = flushCalls += 1L
  }

  /**
   * Hands out one stored piece per pull, capped at `n`: `chunked(16384)` then
   * frames exactly what the transport would write.
   */
  final class PieceReader(pieces: Array[Array[Byte]]) extends Reader.SyncReader[Byte] {
    private var index  = 0
    private var offset = 0
    private var closed = false

    override def close(): Unit     = closed = true
    override def isClosed: Boolean = closed || index >= pieces.length

    override def read[A >: Byte](sentinel: A): A =
      if (isClosed) sentinel
      else {
        val piece = pieces(index)
        if (offset >= piece.length) {
          index += 1
          offset = 0
          read(sentinel)
        } else {
          val byte = piece(offset)
          offset += 1
          byte.asInstanceOf[A]
        }
      }

    override def readN[A >: Byte](n: Int): Chunk[A] =
      if (isClosed || n <= 0) Chunk.empty
      else {
        val piece = pieces(index)
        val take  = math.min(n, piece.length - offset)
        val out   = Chunk.fromArray(java.util.Arrays.copyOfRange(piece, offset, offset + take))
        offset += take
        if (offset >= piece.length) {
          index += 1
          offset = 0
        }
        out.asInstanceOf[Chunk[A]]
      }
  }
}
