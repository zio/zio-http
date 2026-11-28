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

package zio.http.h1bench

import java.util.concurrent.TimeUnit

import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import zio.blocks.chunk.Chunk

/**
 * A/B of the HTTP/1.1 slice-header pipeline on the merged H1 decoder.
 *
 *   - `base`: `new H1Decoder().feed(wire)` then the transport's `buildHeaders`
 *     (`toFieldPairs` → `HeadersBuilder.make` → `add` → `build`).
 *   - `slice`: `H1SliceDecoder.decode(wire)` then `Headers.fromSlices`, which
 *     wraps the retained byte/offset arrays without copying or materialising
 *     per-field `String`s.
 *
 * Both arms consume `size`, `rawGet("content-type")` and blackhole the returned
 * value. Run with `-prof gc` for `gc.alloc.rate.norm` (B/op).
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 2)
class H1HeaderPipelineBenchmark {

  @Param(Array("base", "slice", "eager", "production"))
  var arm: String = null

  @Param(Array("8", "32"))
  var headers: Int = 0

  private var wire: Chunk[Byte] = null

  /// Reused by the two arms that run the shipped decoder, so the 8 KB decoder
  /// buffer is allocated once per trial rather than once per operation.
  private var decoder: zio.http.h1.H1Decoder = null

  @Setup
  def setup(): Unit = {
    wire = H1PipelineCorpus.wire(headers)
    decoder = new zio.http.h1.H1Decoder()
  }

  @Benchmark
  def pipeline(bh: Blackhole): Unit = {
    val result =
      if (arm == "base") H1Pipeline.base(wire)
      else if (arm == "slice") H1Pipeline.slice(wire)
      else if (arm == "eager") H1Pipeline.eager(wire, decoder)
      else H1Pipeline.production(wire, decoder)
    result match {
      case Right(hs)   =>
        bh.consume(hs.size)
        val contentType = hs.rawGet("content-type")
        bh.consume(contentType)
      case Left(error) =>
        throw new IllegalStateException(error.toString)
    }
  }
}
