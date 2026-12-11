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
package zio.http.h1

import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import org.openjdk.jmh.annotations._
import org.openjdk.jmh.infra.Blackhole

import scala.compiletime.uninitialized

/**
 * H1 deadline arming: the old per-deadline virtual-thread sleep vs the shared
 * [[java.util.concurrent.ScheduledThreadPoolExecutor]].
 *
 * Every op arms a 60 s deadline and cancels it immediately, mirroring a
 * completed request turn (`newRequestGuard` arms the request and idle
 * deadlines, both cancelled when the turn ends; nothing fires). A 10k-arm burst
 * reports the [[java.lang.management.ThreadMXBean]] count before and after each
 * arm. `ThreadMXBean` counts platform threads only (JEP 444), so the `base` arm
 * also reports its live virtual deadline threads explicitly.
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@Fork(value = 2)
class H1DeadlineBenchmark {

  @Param(Array("base", "scheduled"))
  var mode: String = uninitialized

  private var baseMode: Boolean = false

  private val noopExpire = () => ()

  /** `base`-only instrumentation: virtual deadline threads currently alive. */
  private val virtualLive = new AtomicInteger(0)

  /**
   * The pre-scheduler arming logic, kept private here so the benchmark measures
   * the real baseline: one virtual thread per deadline, sleeping until
   * cancelled or expired.
   */
  private def armBase(timeoutMs: Long, onExpire: () => Unit): () => Unit =
    if (timeoutMs <= 0L) () => ()
    else {
      val live   = new AtomicBoolean(true)
      val thread = Thread
        .ofVirtual()
        .name("h1-deadline-bench")
        .start(new Runnable {
          def run(): Unit = {
            virtualLive.incrementAndGet()
            try {
              Thread.sleep(timeoutMs)
              if (live.compareAndSet(true, false)) onExpire()
            } catch {
              case _: InterruptedException => ()
            } finally virtualLive.decrementAndGet()
          }
        })
      () => if (live.compareAndSet(true, false)) thread.interrupt()
    }

  private def arm(): () => Unit =
    if (baseMode) armBase(60000L, noopExpire)
    else H1Transport.armDeadline(60000L, noopExpire)

  @Benchmark
  def armAndCancel(bh: Blackhole): Unit = {
    val cancel = arm()
    bh.consume(cancel)
    cancel()
  }

  /**
   * Thread-count delta over a 10k-arm burst. `before`/`afterArm` bracket the
   * burst while every arm is still live; `afterCancel` shows the post-cleanup
   * footprint. Both mechanisms are initialized once before the bracket so
   * one-time scheduler/ForkJoin-pool startup is not attributed to the burst.
   */
  @Setup(Level.Trial)
  def setUp(): Unit = {
    baseMode = mode == "base"
    H1Transport.armDeadline(60000L, noopExpire)()
    armBase(60000L, noopExpire)()
    Thread.sleep(50L)

    val bean            = ManagementFactory.getThreadMXBean
    val cancels         = new Array[() => Unit](10000)
    virtualLive.set(0)
    val before          = bean.getThreadCount
    var i               = 0
    while (i < 10000) {
      cancels(i) = arm()
      i += 1
    }
    val afterArm        = bean.getThreadCount
    val liveAtArm       = virtualLive.get()
    i = 0
    while (i < 10000) {
      cancels(i)()
      i += 1
    }
    var spins           = 0
    while (virtualLive.get() > 0 && spins < 100) {
      Thread.sleep(10L)
      spins += 1
    }
    val afterCancel     = bean.getThreadCount
    val liveAfterCancel = virtualLive.get()
    println(
      s"[H1DeadlineBenchmark] mode=$mode burst=10000 threadCount before=$before " +
        s"afterArm=$afterArm afterCancel=$afterCancel deltaAfterArm=${afterArm - before} " +
        s"deltaAfterCancel=${afterCancel - before} liveVirtualDeadlineThreads " +
        s"afterArm=$liveAtArm afterCancel=$liveAfterCancel",
    )
  }
}
