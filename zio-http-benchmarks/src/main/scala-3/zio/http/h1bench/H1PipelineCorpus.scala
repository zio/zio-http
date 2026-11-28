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

import java.nio.charset.StandardCharsets

import zio.blocks.chunk.Chunk

/**
 * Shared HTTP/1.1 request-head corpus for the header-pipeline A/B.
 *
 * The first eight fields are realistic and deliberately exercise the wire
 * shapes the pipeline must handle: mixed-case names (`hOsT`, `accept`), a value
 * that names the UTF-8 charset, a duplicate header under different letter case
 * (`X-Forwarded-For` / `x-forwarded-for`), and the mandatory `Host` plus a
 * `Content-Length: 0` so framing resolves to an empty body. Fields 9..n are
 * fillers so the same corpus scales to 32 headers.
 *
 * Every byte is ASCII: the merged decoder materialises header text as
 * ISO-8859-1 and rejects bytes >= 0x80 (`H1Validation.isHeaderValue`), while
 * `Headers.fromSlices` decodes values as UTF-8. Keeping the wire ASCII is what
 * makes the two `Headers` arms byte-for-byte comparable (see the equivalence
 * spec / report for the non-ASCII divergence this pins down).
 */
object H1PipelineCorpus {

  val MinHeaders: Int = 8

  def wire(n: Int): Chunk[Byte] = {
    require(n >= MinHeaders, s"corpus needs at least $MinHeaders headers, got $n")
    val head = new StringBuilder("GET /bench/items/42 HTTP/1.1\r\n")
    head.append("hOsT: example.com\r\n")
    head.append("User-Agent: zio-http-benchmark/1.0\r\n")
    head.append("accept: application/json, text/plain\r\n")
    head.append("Content-Type: application/json; charset=UTF-8\r\n")
    head.append("content-length: 0\r\n")
    head.append("X-Forwarded-For: 203.0.113.7\r\n")
    head.append("x-forwarded-for: 198.51.100.9\r\n")
    head.append("Connection: keep-alive\r\n")
    var i    = MinHeaders
    while (i < n) {
      head.append("X-Custom-").append(i).append(": value-").append(i).append("\r\n")
      i += 1
    }
    head.append("\r\n")
    Chunk.fromArray(head.toString.getBytes(StandardCharsets.ISO_8859_1))
  }
}
