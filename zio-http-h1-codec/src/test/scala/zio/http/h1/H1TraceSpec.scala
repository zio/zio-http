/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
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

import zio.blocks.chunk.Chunk
import zio.test._

object H1TraceSpec extends ZIOSpecDefault {
  override def spec =
    suite("H1TraceSpec")(
      suite("ring")(
        test("keeps the newest transitions after wrapping") {
          val trace = new H1Trace(capacity = 4, enabled = true)
          var i     = 1
          while (i <= 6) {
            trace.record(H1Trace.State.Headers, H1Trace.Event.Headers, i)
            i += 1
          }

          assertTrue(
            trace.size == 4,
            trace.recorded == 6L,
            trace.dump() ==
              """#3 Headers headers @3
                |#4 Headers headers @4
                |#5 Headers headers @5
                |#6 Headers headers @6""".stripMargin,
          )
        },
        test("dump renders transitions oldest first, one readable line each") {
          val trace = new H1Trace(capacity = 8, enabled = true)
          trace.record(H1Trace.State.Headers, H1Trace.Event.ReqLine, 0)
          trace.record(H1Trace.State.AfterHeaders, H1Trace.Event.Headers, 14)
          trace.record(H1Trace.State.BodyFixed, H1Trace.Event.Body, 30)
          trace.record(H1Trace.State.ReqLine, H1Trace.Event.Emit, 35)

          assertTrue(
            trace.dump() ==
              """#1 Headers req-line @0
                |#2 AfterHeaders headers @14
                |#3 BodyFixed body @30
                |#4 ReqLine emit @35""".stripMargin,
          )
        },
        test("dump limit keeps only the newest transitions") {
          val trace = new H1Trace(capacity = 4, enabled = true)
          var i     = 1
          while (i <= 6) {
            trace.record(H1Trace.State.Headers, H1Trace.Event.Headers, i)
            i += 1
          }

          assertTrue(
            trace.dump(2) ==
              """#5 Headers headers @5
                |#6 Headers headers @6""".stripMargin,
          )
        },
        test("disabled trace records nothing and keeps no ring") {
          val trace = new H1Trace(capacity = 4, enabled = false)
          trace.record(H1Trace.State.Headers, H1Trace.Event.ReqLine, 0)
          trace.record(H1Trace.State.AfterHeaders, H1Trace.Event.Headers, 10)

          assertTrue(trace.size == 0, trace.recorded == 0L, trace.dump() == "", trace.dump(4) == "")
        },
      ),
      suite("decoder wiring")(
        test("a chunked request records every request-path state transition") {
          val trace   = new H1Trace(enabled = true)
          val decoder = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer, trace)
          val result  = decoder.feed(
            wire(
              "POST /upload HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
            ),
          )

          val transitions = trace.dump().linesIterator.map(_.split(' ').drop(1).take(2).mkString(" ")).toList

          assertTrue(
            result.isRight,
            transitions == List(
              "Headers req-line",
              "AfterHeaders headers",
              "ChunkSize body",
              "ChunkData chunk",
              "ChunkSize chunk",
              "ChunkTrailer chunk",
              "ReqLine emit",
            ),
          )
        },
        test("a rejected request ends the trace with an error transition") {
          val trace   = new H1Trace(enabled = true)
          val decoder = new H1Decoder(H1Limits.Default, _ => BodyPolicy.Buffer, trace)
          val result  = decoder.feed(wire("GET /hello HTTP/1.1\r\nHost: example.com\r\nBad Header\r\n\r\n"))

          val transitions = trace.dump().linesIterator.map(_.split(' ').drop(1).take(2).mkString(" ")).toList

          assertTrue(
            result.isLeft,
            decoder.poisoned,
            transitions == List("Headers req-line", "Headers error"),
          )
        },
      ),
      test("the opt-in property is read from zio.http.fsm.trace") {
        assertTrue(H1Trace.PropertyName == "zio.http.fsm.trace")
      },
    )

  private def wire(s: String): Chunk[Byte] =
    Chunk.fromArray(s.getBytes("ISO-8859-1"))
}
