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

package zio.http.benchmarks.e2e

import zio._
import zio.test._

/**
 * Smoke coverage for [[H1LoadHarness]]: a real loopback `LoomServer` with four
 * keep-alive sockets must answer 200 requests with zero errors and strictly
 * non-decreasing nearest-rank percentiles. Kept tiny (well under ten seconds)
 * so it runs on every test invocation; the throughput numbers themselves are
 * not asserted, only their plausibility.
 */
object H1LoadHarnessSpec extends ZIOSpecDefault {

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1LoadHarnessSpec")(
      test("four keep-alive connections complete 200 requests with ordered percentiles") {
        ZIO.attemptBlocking {
          val report = H1LoadHarness.run(
            H1LoadHarness.HarnessConfig(
              scenarios = List(H1LoadHarness.Scenario.GetSmall),
              connections = 4,
              requests = 200L,
              warmupRequests = 20L,
            ),
          )
          val result = report.results.head
          val p      = result.percentiles
          assertTrue(
            report.results.size == 1,
            result.requests == 200L,
            result.errors == 0L,
            result.wallNanos > 0L,
            result.requestsPerSecond > 0.0,
            p.p50Nanos > 0L,
            p.p50Nanos <= p.p90Nanos,
            p.p90Nanos <= p.p99Nanos,
            p.p99Nanos <= p.p999Nanos,
            report.totalErrors == 0L,
          )
        }
      } @@ TestAspect.timeout(20.seconds),
      test("nearest-rank percentiles are monotone and clamp at the sample maximum") {
        val sorted = Array(10L, 20L, 30L, 40L, 50L, 60L, 70L, 80L, 90L, 100L)
        assertTrue(
          H1LoadHarness.Percentiles.percentile(sorted, 0.5) == 50L,
          H1LoadHarness.Percentiles.percentile(sorted, 0.9) == 90L,
          H1LoadHarness.Percentiles.percentile(sorted, 0.99) == 100L,
          H1LoadHarness.Percentiles.fromSorted(sorted) == H1LoadHarness.Percentiles(50L, 90L, 100L, 100L),
        )
      } @@ TestAspect.timeout(5.seconds),
    )
}
