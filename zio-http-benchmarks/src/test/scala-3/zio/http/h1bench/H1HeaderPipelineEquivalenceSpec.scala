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

import zio.test._

/**
 * Golden equivalence for the benchmark corpus: the shipped slice pipeline
 * (`H1Decoder` -> `Headers.fromSlices`) and the reference slice decoder must
 * produce exactly the same `Headers` as the pre-slice string pipeline
 * (`H1StringDecoder` -> `toFieldPairs` -> `HeadersBuilder` -> `build`).
 *
 * `Headers` equality compares ordered lower-case `(name, value)` pairs, so this
 * validates byte-slice parsing, case-insensitive lookup and impostor-free
 * duplicate preservation against the reference decoder.
 */
object H1HeaderPipelineEquivalenceSpec extends ZIOSpecDefault {

  private val corpusSpecs =
    List(8, 32).map { n =>
      test(s"slice, production and base Headers agree for $n headers") {
        val wire  = H1PipelineCorpus.wire(n)
        val base  = H1Pipeline.base(wire)
        val slice = H1Pipeline.slice(wire)
        val prod  = H1Pipeline.production(wire)
        assertTrue(
          base.isRight,
          slice.isRight,
          prod.isRight,
          base == slice,
          base == prod,
          prod.toOption.map(_.size) == Some(n),
          prod.toOption.flatMap(_.rawGet("content-type").toOption) ==
            Some("application/json; charset=UTF-8"),
          prod.toOption.flatMap(_.rawGet("content-type").toOption) ==
            base.toOption.flatMap(_.rawGet("content-type").toOption),
          prod.toOption.map(_.rawGetAll("x-forwarded-for").toList) ==
            Some(List("203.0.113.7", "198.51.100.9")),
          base.toOption.map(_.rawGetAll("x-forwarded-for").toList) ==
            Some(List("203.0.113.7", "198.51.100.9")),
        )
      }
    }

  private val duplicateSpec =
    test("production preserves a duplicate header value in wire order") {
      val prod = H1Pipeline.production(H1PipelineCorpus.wire(8))
      assertTrue(
        prod.toOption.map(_.rawGetAll("x-forwarded-for").toList) ==
          Some(List("203.0.113.7", "198.51.100.9")),
      )
    }

  override def spec =
    suite("H1HeaderPipelineEquivalenceSpec")((corpusSpecs :+ duplicateSpec)*)
}
