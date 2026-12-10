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

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

import scala.compiletime.uninitialized

import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import zio.http.h2.H2IntTable

/**
 * Per-frame stream-table lookup cost: `ConcurrentHashMap[Integer, _]` (`chm`,
 * the shape the connection used before) versus the open-addressed int-keyed
 * [[H2IntTable]] (`table`).
 *
 * `live` seeds 1k or 10k concurrent client stream ids (odd ids, as on the
 * wire); the three arms are the operations the connection performs on a stream:
 * `get` (frame routing), `put` (stream open / re-registration) and `remove`
 * (END_STREAM / RST / GOAWAY cleanup). Keys rotate over the seeded id set, so
 * both arms see the same access pattern and the same live size.
 *
 * `remove` restores the id it just removed (`put`) inside the measured region,
 * because a benchmark iteration cannot leave the table at a different live size
 * than the next one starts from. Both arms pay the same restore, so the delta
 * between them is still the remove cost plus the same insert cost.
 *
 * Do not read absolute numbers off one run: the point is the `chm` vs `table`
 * delta at a fixed `live`. `-prof gc` additionally shows that the `table` arms
 * allocate nothing for the key (no `Integer` boxing).
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
class H2StreamTableBenchmark {

  @Param(Array("chm", "table"))
  var impl: String = uninitialized

  @Param(Array("get", "put", "remove"))
  var op: String = uninitialized

  @Param(Array("1000", "10000"))
  var live: Int = uninitialized

  private var chm: ConcurrentHashMap[Integer, Object] = uninitialized
  private var table: H2IntTable[Object]               = uninitialized
  private var keys: Array[Int]                        = uninitialized
  private var value: Object                           = uninitialized
  private var opFn: () => AnyRef                      = uninitialized
  private var cursor: Int                             = 0
  private var mask: Int                               = 0

  @Setup(Level.Iteration)
  def setup(): Unit = {
    val count = live
    keys = new Array[Int](count)
    var i     = 0
    while (i < count) {
      keys(i) = i * 2 + 1
      i += 1
    }
    value = new Object
    mask = count - 1
    cursor = 0

    chm = new ConcurrentHashMap[Integer, Object](H2StreamTableBenchmark.capacityFor(count))
    table = new H2IntTable[Object](H2StreamTableBenchmark.capacityFor(count))
    i = 0
    while (i < count) {
      chm.put(keys(i), value)
      table.put(keys(i), value)
      i += 1
    }

    opFn = (impl, op) match {
      case ("chm", "get")       => () => chm.get(nextKey())
      case ("chm", "put")       => () => chm.put(nextKey(), value)
      case ("chm", "remove")    =>
        () => {
          val key  = nextKey()
          val prev = chm.remove(key)
          chm.put(key, value)
          prev
        }
      case ("table", "get")     => () => table.get(nextKey())
      case ("table", "put")     => () => table.put(nextKey(), value)
      case ("table", "remove")  =>
        () => {
          val key  = nextKey()
          val prev = table.remove(key)
          table.put(key, value)
          prev
        }
      case (otherImpl, otherOp) =>
        throw new IllegalArgumentException("Unsupported arm: " + otherImpl + "/" + otherOp)
    }
  }

  @Benchmark
  def streamOp(bh: Blackhole): Unit = bh.consume(opFn())

  /** Rotates over the seeded id set without wrapping the live size. */
  private def nextKey(): Int = {
    val index = cursor
    cursor = (cursor + 1) & mask
    keys(index)
  }
}

object H2StreamTableBenchmark {

  /**
   * Power of two >= `count` so the benchmark does not measure resize traffic.
   */
  private def capacityFor(count: Int): Int = {
    var capacity = 16
    while (capacity < count) capacity <<= 1
    capacity
  }
}
