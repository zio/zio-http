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

import java.util.concurrent.TimeUnit

import scala.compiletime.uninitialized

import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import zio.blocks.chunk.Chunk

import zio.http.h2.{H2Frame, FrameCodec}
import zio.http.h2.hpack.{HeaderField, Hpack, HpackDecoder}

/**
 * Per-frame HTTP/2 codec cost: `FrameCodec.decode` and HPACK block decode.
 *
 * Arms:
 *   - `hpack`: `HpackDecoder.decode` of one request header block (16 fields,
 *     mixed static/literal); a fresh decoder per iteration so the dynamic table
 *     evolves the way one connection's does.
 *   - `frame-headers`: `FrameCodec.decode` of a HEADERS frame carrying that
 *     block, padded (the shape a peer sends when it pads).
 *   - `frame-data`: `FrameCodec.decode` of a DATA frame with a 64-byte body.
 *
 * Run with `-prof gc` for `gc.alloc.rate.norm` (B/op).
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1)
class H2CodecBenchmark {

  @Param(Array("hpack", "frame-headers", "frame-data"))
  var arm: String = uninitialized

  private var headersWire: Chunk[Byte] = uninitialized
  private var dataWire: Chunk[Byte]    = uninitialized
  private var decoder: HpackDecoder    = uninitialized

  @Setup
  def setup(): Unit = {
    val block = H2CodecBenchmark.Block
    headersWire = FrameCodec.encode(H2Frame.Headers(1, block, endStream = false, endHeaders = true, padLength = 12))
    dataWire = FrameCodec.encode(H2Frame.Data(1, Chunk.fromArray(new Array[Byte](64)), endStream = true))
  }

  @Setup(Level.Iteration)
  def freshConnection(): Unit =
    decoder = new HpackDecoder()

  @Benchmark
  def decode(bh: Blackhole): Unit =
    if (arm == "hpack") bh.consume(decoder.decode(H2CodecBenchmark.Block))
    else if (arm == "frame-headers") bh.consume(FrameCodec.decode(headersWire))
    else bh.consume(FrameCodec.decode(dataWire))
}

object H2CodecBenchmark {
  val RequestHeaders: List[HeaderField] = List(
    HeaderField(":method", "GET"),
    HeaderField(":scheme", "https"),
    HeaderField(":authority", "benchmark.local"),
    HeaderField(":path", "/h2-codec"),
    HeaderField("user-agent", "zio-http-h2-codec-benchmark"),
    HeaderField("accept", "*/*"),
    HeaderField("accept-encoding", "gzip, deflate"),
    HeaderField("accept-language", "en-US,en;q=0.9"),
    HeaderField("cache-control", "no-cache"),
    HeaderField("content-type", "application/octet-stream"),
    HeaderField("x-request-id", "0123456789abcdef"),
    HeaderField("x-correlation-id", "fedcba9876543210"),
    HeaderField("x-forwarded-for", "203.0.113.7"),
    HeaderField("x-forwarded-proto", "https"),
    HeaderField("cookie", "session=abcdef0123456789; theme=dark"),
    HeaderField("if-none-match", "\"33a64df551425fcc55e4d42a148795d9f25f89d4\""),
  )

  val Block: Chunk[Byte] = Hpack.encode(RequestHeaders)
}
