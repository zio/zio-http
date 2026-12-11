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

import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

import scala.compiletime.uninitialized

import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import zio.blocks.chunk.Chunk

import zio.http.h1.{H1Decoder, H1Request}

/**
 * Per-request H1 read-path allocation benchmark for the per-connection adaptive
 * read buffer.
 *
 * The corpus is one 1 KB POST (8 headers, 64-byte body) delivered either as one
 * read or as 16 reads. `base` reproduces the old transport shape: a fresh 8 KB
 * `Array[Byte]` per request, `Arrays.copyOf` + `Chunk.fromArray` per read, then
 * `feed(Chunk)`. `array` reuses one 1024-byte array per connection and feeds
 * the slice straight into `feed(Array, offset, length)`.
 *
 * Run with `-prof gc` to read `gc.alloc.rate.norm` (B/op); the B/op delta
 * between the two modes is the read-path allocation removed per request.
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
class H1ReadBenchmark {

  @Param(Array("base", "array"))
  var base: String = uninitialized

  @Param(Array("1", "16"))
  var reads: Int = uninitialized

  private val request: Array[Byte]     = H1ReadBenchmark.Corpus
  private val reusedArray: Array[Byte] = new Array[Byte](1024)

  private var decoder: H1Decoder = uninitialized
  private var sliceSize: Int     = 0

  @Setup(Level.Iteration)
  def setup(): Unit = {
    decoder = new H1Decoder()
    sliceSize = (request.length + reads - 1) / reads
  }

  @Benchmark
  def decodeOneRequest(bh: Blackhole): Unit = {
    // `base` keeps the old transport's one 8 KB buffer per request; null in
    // `array` mode so the reused per-connection array is the only storage.
    val baseBuffer =
      if (base == "base") new Array[Byte](8192)
      else null

    var offset  = 0
    var decoded = List.empty[H1Request]
    while (offset < request.length && decoded.isEmpty) {
      val length = math.min(sliceSize, request.length - offset)
      val result =
        if (baseBuffer != null) {
          System.arraycopy(request, offset, baseBuffer, 0, length)
          decoder.feed(Chunk.fromArray(java.util.Arrays.copyOf(baseBuffer, length)))
        } else {
          System.arraycopy(request, offset, reusedArray, 0, length)
          decoder.feed(reusedArray, 0, length)
        }
      offset += length
      result match {
        case Right(messages) => decoded = messages
        case Left(error)     => throw new AssertionError("H1 decode failed: " + error)
      }
    }

    if (decoded.length != 1) throw new AssertionError("expected exactly one decoded request")
    // Forces the 8 KB baseline buffer to materialize for the allocation count.
    bh.consume(baseBuffer)
    bh.consume(decoded)
  }
}

object H1ReadBenchmark {
  val Corpus: Array[Byte] = corpus()

  private def corpus(): Array[Byte] = {
    val body    = "0123456789abcdef" * 4
    val target  = "POST /h1-read"
    val suffix  =
      " HTTP/1.1\r\n" +
        "Host: benchmark.local\r\n" +
        "User-Agent: zio-http-h1-read-benchmark\r\n" +
        "Accept: */*\r\n" +
        "Content-Type: application/octet-stream\r\n" +
        "Content-Length: 64\r\n" +
        "X-Request-Id: 0123456789abcdef\r\n" +
        "X-Correlation-Id: fedcba9876543210\r\n" +
        "Connection: keep-alive\r\n" +
        "\r\n" +
        body
    val padding = 1024 - target.length - suffix.length
    require(padding >= 0, s"benchmark corpus base is longer than 1 KB: $padding")
    (target + ("p" * padding) + suffix).getBytes(StandardCharsets.ISO_8859_1)
  }
}
