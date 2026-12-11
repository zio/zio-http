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

import zio.http.h1.H1Decoder

/**
 * Client response-decode benchmark contrasting the old restart-per-feed parser
 * with the resumable cursor parser.
 *
 * The corpus is one 200 response whose head is either 1 KB or 8 KB and whose
 * fixed body is 4 KB, delivered in reads of 1, 8, 64 or 1024 bytes. `restart`
 * runs [[LegacyRestartParser]]: a local replica of the pre-cursor shape, which
 * re-scans status line, header section and body from index 0 on every feed
 * (`indexOfLF` over the buffered prefix plus a `String` per line). `cursor`
 * feeds the new [[H1Decoder.feedResponse]], whose persisted cursor and state
 * machine touch each buffered byte O(1) times.
 *
 * The arms differ only in parser work: both copy each read into a `Chunk`, so
 * the gap is the quadratic re-scan the cursor removes. Deliberately not run as
 * part of the build - run it manually with `benchmarks.jvm[3.9.0].runJmh`.
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
class H1ResponseDecodeBenchmark {

  @Param(Array("restart", "cursor"))
  var parser: String = uninitialized

  @Param(Array("1", "8", "64", "1024"))
  var chunk: Int = uninitialized

  @Param(Array("1024", "8192"))
  var head: Int = uninitialized

  private var message: Array[Byte] = uninitialized

  @Setup(Level.Iteration)
  def setup(): Unit =
    message = H1ResponseDecodeBenchmark.corpus(head)

  @Benchmark
  def decodeOneResponse(bh: Blackhole): Unit = {
    var offset = 0
    var done   = false
    val cursor = if (parser == "cursor") new H1Decoder() else null
    val legacy = if (parser == "restart") new LegacyRestartParser() else null

    while (offset < message.length && !done) {
      val length = math.min(chunk, message.length - offset)
      val read   = Chunk.fromArray(java.util.Arrays.copyOfRange(message, offset, offset + length))
      if (cursor != null) {
        cursor.feedResponse(read, "GET") match {
          case Right(messages) =>
            done = messages.nonEmpty
            bh.consume(messages)
          case Left(error)     => throw new AssertionError("H1 response decode failed: " + error)
        }
      } else {
        done = legacy.feed(read)
      }
      offset += length
    }

    if (!done) throw new AssertionError("message did not complete: " + parser + "/" + chunk + "/" + head)
  }
}

object H1ResponseDecodeBenchmark {

  /**
   * One valid response: status line, `Content-Length: 4096`, padding headers
   * sized so the head is exactly `headBytes`, and a 4 KB body. Every header
   * value stays under `maxHeaderValueLength` (8192) and the header section
   * stays under `maxHeaderSectionBytes` (32768).
   */
  def corpus(headBytes: Int): Array[Byte] = {
    val status = "HTTP/1.1 200 OK\r\n"
    val length = "Content-Length: 4096\r\n"
    val blank  = "\r\n"
    val fixed  = status.length + length.length + 4
    val pad    = headBytes - fixed
    require(pad > 7 && pad - 7 <= 8192, s"head size $headBytes cannot be padded legally")
    val value  = "p" * (pad - 7)
    val head   = status + length + "X-Pad: " + value + "\r\n" + blank
    require(head.length == headBytes, s"head is ${head.length} bytes, expected $headBytes")
    head.getBytes(StandardCharsets.ISO_8859_1) ++ Array.fill[Byte](4096)('b'.toByte)
  }
}

/**
 * Local replica of the pre-cursor response parser: it accumulates the reads and
 * restarts a full parse from index 0 on every feed, materialising a `String`
 * per line and re-scanning the whole buffered prefix. Only what the benchmark
 * corpus needs is implemented (status line, header section, `Content-Length`
 * body); bounds are not modelled because the corpus is legal by construction.
 */
private[benchmarks] final class LegacyRestartParser {

  private var bytes: Array[Byte] = Array.emptyByteArray

  /** Appends one read and restarts a full parse over the whole buffer. */
  def feed(read: Chunk[Byte]): Boolean = {
    val length = read.length
    val grown  = new Array[Byte](bytes.length + length)
    System.arraycopy(bytes, 0, grown, 0, bytes.length)
    read.copyToArray(grown, bytes.length, length)
    bytes = grown
    complete()
  }

  /**
   * The pre-cursor shape: one `String` for the whole buffer, a fresh
   * `substring`/`split` scan from byte 0, and a `String` per header line.
   */
  private def complete(): Boolean = {
    val text    = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
    val headEnd = text.indexOf("\r\n\r\n")
    if (headEnd < 0 || !text.startsWith("HTTP/1.1 ")) false
    else {
      var contentLength = -1L
      val lines         = text.substring(0, headEnd).split("\r\n")
      var i             = 1
      while (i < lines.length) {
        val line  = lines(i)
        val colon = line.indexOf(':')
        if (colon > 0 && line.substring(0, colon).equalsIgnoreCase("Content-Length"))
          contentLength = line.substring(colon + 1).trim.toLong
        i += 1
      }
      if (contentLength < 0L) true
      else (text.length - (headEnd + 4)).toLong >= contentLength
    }
  }
}
