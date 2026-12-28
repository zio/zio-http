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

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.zip.{CRC32, Deflater, Inflater}

import scala.compiletime.uninitialized

import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import zio.blocks.async.block
import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream

import zio.http.{Coding, CompressionAlgorithm}
import zio.http.compression.{CompressionEngine, JdkBackend, NativeBackend, StreamCompression}

/**
 * Compression throughput/allocation comparison.
 *
 * Arms:
 *   - `legacy-gzip`: the pre-rewrite pipeline shape (16 KiB re-chunking,
 *     per-chunk `toArray` + `ByteArrayOutputStream` + `toByteArray`, fresh
 *     `Deflater`/`Inflater` per stream, gzip framing + CRC32 in Scala).
 *   - `jdk-gzip`: new portable engine + JDK raw-DEFLATE backend.
 *   - `native-gzip`, `native-deflate`, `native-brotli`, `native-zstd`: new
 *     engine + native FFM backend over zlib-ng / libbrotli / libzstd.
 *
 * Run with `-prof gc` for `gc.alloc.rate.norm` (bytes/op). Needs
 * `ZIO_HTTP_COMPRESSION_NATIVE_PATH` (or `-Dzio.http.compression.native.path`)
 * for the native arms.
 */
@BenchmarkMode(Array(Mode.Throughput))
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 2)
class CompressionBenchmark {

  @Param(Array("legacy-gzip", "jdk-gzip", "native-gzip", "native-deflate", "native-brotli", "native-zstd"))
  var arm: String = uninitialized

  private var payload: Array[Byte]            = uninitialized
  private var compressed: Array[Byte]         = uninitialized
  private var coding: Coding                  = uninitialized
  private var algorithm: CompressionAlgorithm = uninitialized
  private var useLegacy: Boolean              = false
  private var useJdk: Boolean                 = false

  @Setup(Level.Trial)
  def setup(): Unit = {
    payload = CompressionBenchmark.Payload
    arm match {
      case "legacy-gzip"    =>
        useLegacy = true
        coding = Coding.Gzip
        algorithm = CompressionAlgorithm.Gzip(6)
      case "jdk-gzip"       =>
        useJdk = true
        coding = Coding.Gzip
        algorithm = CompressionAlgorithm.Gzip(6)
      case "native-gzip"    =>
        coding = Coding.Gzip
        algorithm = CompressionAlgorithm.Gzip(6)
      case "native-deflate" =>
        coding = Coding.Deflate
        algorithm = CompressionAlgorithm.Deflate(6)
      case "native-brotli"  =>
        coding = Coding.Brotli
        algorithm = CompressionAlgorithm.Brotli(quality = 4)
      case "native-zstd"    =>
        coding = Coding.Zstd
        algorithm = CompressionAlgorithm.Zstd(level = 3)
      case other            => throw new IllegalArgumentException("unknown arm: " + other)
    }
    if (useLegacy) compressed = collect(legacyGzipCompress(stream(payload))).toArray
    else {
      val backend = if (useJdk) JdkBackend else NativeBackend
      compressed = collect(
        StreamCompression.encode(backend, algorithm, stream(payload)),
      ).toArray
    }
    System.err.println(s"[CompressionBenchmark] arm=$arm payload=${payload.length} compressed=${compressed.length}")
  }

  @Benchmark
  def compress(bh: Blackhole): Unit = {
    val result =
      if (useLegacy) collect(legacyGzipCompress(stream(payload)))
      else {
        val backend = if (useJdk) JdkBackend else NativeBackend
        collect(StreamCompression.encode(backend, algorithm, stream(payload)))
      }
    bh.consume(result)
  }

  @Benchmark
  def decompress(bh: Blackhole): Unit = {
    val result =
      if (useLegacy) collect(legacyGzipDecompress(stream(compressed)))
      else {
        val backend = if (useJdk) JdkBackend else NativeBackend
        collect(
          StreamCompression.decode(
            backend,
            Vector(coding),
            CompressionEngine.effectiveZstdWindowLog(zio.http.DecompressionConfig.default),
            64L * 1024L * 1024L,
            limit => new RuntimeException("too large " + limit),
            detail => new RuntimeException(detail),
            stream(compressed),
          ),
        )
      }
    bh.consume(result)
  }

  private def stream(bytes: Array[Byte]): Stream[Nothing, Byte] =
    Stream.fromChunk(Chunk.fromArray(bytes))

  private def collect(stream: Stream[Nothing, Byte]): Chunk[Byte] =
    stream.runCollect match {
      case Right(chunk) => chunk
      case Left(error)  => throw error
    }

  // ---- legacy (pre-rewrite) pipeline shape --------------------------------

  private val LegacyChunkSize: Int    = 16 * 1024
  private val LegacyOutBuffer: Int    = 8 * 1024
  private val GzipHeader: Array[Byte] =
    Array[Byte](0x1f, 0x8b.toByte, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff.toByte)

  private def legacyGzipCompress(input: Stream[Nothing, Byte]): Stream[Nothing, Byte] =
    Stream.suspend {
      val deflater      = new Deflater(6, true)
      val crc           = new CRC32
      val outBuf        = new Array[Byte](LegacyOutBuffer)
      var totalIn       = 0L
      var headerWritten = false

      def writeHeader(out: ByteArrayOutputStream): Unit =
        if (!headerWritten) {
          headerWritten = true
          out.write(GzipHeader)
        }

      def feed(chunk: Chunk[Byte]): Chunk[Byte] =
        if (chunk.isEmpty) Chunk.empty
        else {
          val out      = new ByteArrayOutputStream(math.max(64, chunk.length + 64))
          writeHeader(out)
          val bytes    = chunk.toArray
          crc.update(bytes)
          totalIn += bytes.length.toLong
          deflater.setInput(bytes)
          var continue = true
          while (continue && !deflater.needsInput()) {
            val n = deflater.deflate(outBuf, 0, outBuf.length, Deflater.NO_FLUSH)
            if (n > 0) out.write(outBuf, 0, n)
            else if (deflater.finished() || deflater.needsInput()) continue = false
            else throw new IllegalStateException("Deflater made no progress")
          }
          Chunk.fromArray(out.toByteArray)
        }

      def finish(): Chunk[Byte] = {
        val out = new ByteArrayOutputStream(64)
        writeHeader(out)
        deflater.finish()
        while (!deflater.finished()) {
          val n = deflater.deflate(outBuf, 0, outBuf.length, Deflater.NO_FLUSH)
          if (n > 0) out.write(outBuf, 0, n)
          else if (!deflater.finished()) throw new IllegalStateException("Deflater made no progress while finishing")
        }
        writeIntLE(out, crc.getValue.toInt)
        writeIntLE(out, totalIn.toInt)
        Chunk.fromArray(out.toByteArray)
      }

      val chunks   =
        input.chunked(LegacyChunkSize).mapAccum(())((_, chunk) => ((), feed(chunk)))
      val withTail = chunks.concat(Stream.suspend(Stream.fromChunk(Chunk.single(finish()))))
      withTail.flatMap((chunk: Chunk[Byte]) => Stream.fromChunk(chunk)).ensuring(deflater.end())
    }

  private def writeIntLE(out: ByteArrayOutputStream, value: Int): Unit = {
    out.write(value & 0xff)
    out.write((value >>> 8) & 0xff)
    out.write((value >>> 16) & 0xff)
    out.write((value >>> 24) & 0xff)
  }

  private def legacyGzipDecompress(input: Stream[Nothing, Byte]): Stream[Nothing, Byte] =
    Stream.suspend {
      val inflater    = new Inflater(true)
      val crc         = new CRC32
      val outBuf      = new Array[Byte](LegacyOutBuffer)
      val trailerBuf  = new Array[Byte](8)
      var headerDone  = false
      var headerPos   = 0
      var payloadDone = false
      var trailerLen  = 0
      var finished    = false
      var totalOut    = 0L

      def collectTrailer(bytes: Array[Byte], start: Int, end: Int): Unit = {
        var pos = start
        while (pos < end && trailerLen < 8) {
          trailerBuf(trailerLen) = bytes(pos)
          trailerLen += 1
          pos += 1
        }
        if (trailerLen == 8) {
          val expectedCrc  = readIntLE(trailerBuf, 0) & 0xffffffffL
          val expectedSize = readIntLE(trailerBuf, 4) & 0xffffffffL
          if (expectedCrc != (crc.getValue & 0xffffffffL)) throw new IllegalStateException("gzip CRC mismatch")
          if (expectedSize != (totalOut & 0xffffffffL)) throw new IllegalStateException("gzip size mismatch")
          finished = true
          if (pos < end) throw new IllegalStateException("trailing bytes after gzip stream")
        }
      }

      def feed(chunk: Chunk[Byte]): Chunk[Byte] = {
        if (chunk.isEmpty) Chunk.empty
        else {
          val out   = new ByteArrayOutputStream(64)
          val bytes = chunk.toArray
          var off   = 0
          if (!headerDone) {
            while (off < bytes.length && headerPos < 10) {
              val b = bytes(off) & 0xff
              if (headerPos == 0 && b != 0x1f) throw new IllegalStateException("invalid gzip magic")
              if (headerPos == 1 && b != 0x8b) throw new IllegalStateException("invalid gzip magic")
              if (headerPos == 2 && b != 0x08) throw new IllegalStateException("invalid gzip method")
              headerPos += 1
              off += 1
            }
            if (headerPos == 10) headerDone = true
          }
          if (off < bytes.length && !payloadDone) {
            inflater.setInput(bytes, off, bytes.length - off)
            var more = true
            while (more) {
              val n = inflater.inflate(outBuf)
              if (n > 0) {
                out.write(outBuf, 0, n)
                crc.update(outBuf, 0, n)
                totalOut += n.toLong
              } else if (inflater.finished()) {
                payloadDone = true
                val remaining = inflater.getRemaining
                collectTrailer(bytes, bytes.length - remaining, bytes.length)
                more = false
              } else if (inflater.needsInput()) more = false
              else if (inflater.needsDictionary()) throw new IllegalStateException("dictionary")
              else throw new IllegalStateException("stalled")
            }
          } else if (payloadDone && off < bytes.length) collectTrailer(bytes, off, bytes.length)
          Chunk.fromArray(out.toByteArray)
        }
      }

      def finish(): Chunk[Byte] = {
        if (!headerDone) throw new IllegalStateException("truncated gzip header")
        if (!payloadDone) throw new IllegalStateException("truncated gzip stream")
        if (trailerLen < 8 || !finished) throw new IllegalStateException("truncated gzip trailer")
        Chunk.empty
      }

      val chunks   =
        input.chunked(LegacyChunkSize).mapAccum(())((_, chunk) => ((), feed(chunk)))
      val withTail = chunks.concat(Stream.suspend(Stream.fromChunk(Chunk.single(finish()))))
      withTail.flatMap((chunk: Chunk[Byte]) => Stream.fromChunk(chunk)).ensuring(inflater.end())
    }

  private def readIntLE(bytes: Array[Byte], offset: Int): Int =
    (bytes(offset) & 0xff) |
      ((bytes(offset + 1) & 0xff) << 8) |
      ((bytes(offset + 2) & 0xff) << 16) |
      ((bytes(offset + 3) & 0xff) << 24)
}

object CompressionBenchmark {
  val Payload: Array[Byte] = {
    val sb = new StringBuilder(200000)
    var i  = 0
    while (sb.length < 128 * 1024) {
      sb.append("""{"id":""")
        .append(i)
        .append(""","name":"zio-http","tags":["compression","streaming","performance"],"ok":true}""")
      sb.append('\n')
      i += 1
    }
    sb.toString.getBytes(StandardCharsets.UTF_8)
  }
}
