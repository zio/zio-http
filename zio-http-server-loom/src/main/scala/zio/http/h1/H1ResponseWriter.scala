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

import java.io.OutputStream
import java.nio.charset.StandardCharsets

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream

import zio.http.{Method, Response}

/**
 * H1 response wire writers, split out of [[H1Transport]] so the framing rules
 * are unit-testable against a counting `OutputStream` (see
 * `H1WriteBatchingSpec`).
 *
 * Syscall budget per response, on a plain JDK socket stream:
 *   - materialized body (single known `Chunk`, including the empty one): the
 *     strict encoder yields head and body as one array, so the whole message is
 *     one `write` + one `flush`;
 *   - bodyless (HEAD, 1xx/204/304): one `write` + one `flush` for the head;
 *   - error responses: head and body are joined into one array, one `write` +
 *     one `flush` (was head write, body write, flush);
 *   - chunked: the head keeps its own write and flush (headers never wait for
 *     the first body chunk), then every chunk frame (`size`, payload, CRLF) is
 *     staged in the per-connection [[WriteBuffer]] and leaves as one `write`
 *     per flush instead of four.
 *
 * Batching across frames is bounded, never unbounded: a frame is staged only
 * while the source is still handing out data. A pull shorter than
 * [[H1ResponseWriter.StreamChunkSize]] is a delivery boundary (the source
 * needed a fresh read), so the buffer flushes there to keep the per-chunk
 * pacing the transport promises; a full pull means more bytes were already
 * buffered, so staging continues until [[H1ResponseWriter.FlushThreshold]]. The
 * staging cost is therefore bounded by the threshold plus one frame, and a
 * stalled stream still delivers every chunk it has produced.
 */
private[http] object H1ResponseWriter {

  /**
   * Pull size for chunked bodies. Also the largest wire chunk, so a pull that
   * fills it is the signal that the source is not at a delivery boundary.
   */
  val StreamChunkSize: Int = 16384

  /**
   * Staged bytes are flushed at this size. Must exceed one full frame, else a
   * full-chunk source could never batch a second frame.
   */
  val FlushThreshold: Int = 2 * StreamChunkSize

  private val Crlf: Array[Byte] = Array[Byte]('\r', '\n')

  private[h1] val HexDigits: Array[Byte] = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII)

  private val TerminalChunk: Array[Byte] = "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

  private val EmptyChunk: Chunk[Byte] = Chunk.fromArray(new Array[Byte](0))

  /**
   * Mid-stream abort marker: the response started (framing on the wire) and
   * then failed, so the connection must close with no error response.
   * Stackless: aborts are routine control flow, not defects.
   */
  final class WriteAborted extends RuntimeException("H1 response aborted") {
    override def fillInStackTrace(): Throwable = this
  }

  /**
   * Writes one response and returns whether the connection may serve another
   * turn. `writeBuffer` is the per-connection staging buffer; it is used by the
   * chunked path only and is always empty when this returns.
   */
  def writeResponse(
    method: Method,
    request: H1Request,
    response: Response,
    output: OutputStream,
    writeBuffer: WriteBuffer,
    forceClose: Boolean = false,
  ): Boolean = {
    // A `Connection: close` request wins, and a draining server pins close so
    // the connection ends after this in-flight turn.
    val mustClose =
      forceClose || H1ModelConversion.connectionPreference(request.headers) == H1ConnectionPreference.Close
    val status    = response.status.code
    val isHead    = method == Method.HEAD
    val bodyless  = isHead || status == 204 || status == 304 || (status >= 100 && status <= 199)
    if (bodyless) {
      val base                   = stripFraming(response.headers.toList)
      // A HEAD response may advertise the representation length (RFC 9110
      // 8.6), but 1xx/204/304 must not carry Content-Length at all; the
      // hardened encoder rejects that combination, so omit it here.
      val headMayAdvertiseLength =
        isHead && !(status == 204 || status == 304 || (status >= 100 && status <= 199))
      val withLen                =
        if (headMayAdvertiseLength) {
          response.body.length.toOption match {
            case Some(length) => base :+ ("content-length" -> length.toString)
            case None         => base
          }
        } else base
      toH1Headers(withLen) match {
        case None          =>
          writeError(output, 500, "Internal Server Error")
          false
        case Some(headers) =>
          writeEncoded(
            output,
            H1Response(
              status,
              response.status.text,
              headers,
              EmptyChunk,
              H1BodyFraming.Empty,
              H1Headers.Empty,
            ),
            mustClose,
          ) match {
            case None           =>
              writeError(output, 500, "Internal Server Error")
              false
            case Some(keepOpen) => keepOpen
          }
      }
    } else {
      response.body.toStream.knownChunk match {
        case Some(chunk) =>
          toH1Headers(stripFraming(response.headers.toList)) match {
            case None          =>
              writeError(output, 500, "Internal Server Error")
              false
            case Some(headers) =>
              val framing   = H1BodyFraming.Fixed(chunk.length.toLong)
              val h1message = H1Response(status, response.status.text, headers, chunk, framing, H1Headers.Empty)
              writeEncoded(output, h1message, mustClose) match {
                case None           =>
                  writeError(output, 500, "Internal Server Error")
                  false
                case Some(keepOpen) => keepOpen
              }
          }
        case None        =>
          if (response.body.length.contains(0L)) {
            toH1Headers(stripFraming(response.headers.toList)) match {
              case None          =>
                writeError(output, 500, "Internal Server Error")
                false
              case Some(headers) =>
                val framing   = H1BodyFraming.Fixed(0L)
                val h1message = H1Response(status, response.status.text, headers, EmptyChunk, framing, H1Headers.Empty)
                writeEncoded(output, h1message, mustClose) match {
                  case None           =>
                    writeError(output, 500, "Internal Server Error")
                    false
                  case Some(keepOpen) => keepOpen
                }
            }
          } else writeChunked(response, output, writeBuffer, mustClose)
      }
    }
  }

  /**
   * Materialized-path writer: the strict codec owns the exact wire shape, so a
   * `Left` here (`None`) means the handler produced an unserializable response
   * (unknown status, bad header) and the connection must not stay open. The
   * encoder returns head and body as one chunk, so the whole message is a
   * single `write` with no per-frame flush.
   */
  def writeEncoded(output: OutputStream, response: H1Response, mustClose: Boolean): Option[Boolean] = {
    val preference =
      H1ModelConversion.connectionPreference(response.headers) == H1ConnectionPreference.Close
    // Authoritative close: a handler `keep-alive` must not survive a
    // `Connection: close` request — strip any Connection header, then pin close.
    val headers    =
      if (mustClose) pinClose(response.headers)
      else response.headers
    H1Encoder.encodeResponse(response.copy(headers = headers)) match {
      case Left(_)      => None
      case Right(bytes) =>
        try {
          output.write(bytes.toArray)
          output.flush()
          Some(!(mustClose || preference))
        } catch {
          case NonFatal(_) => Some(false)
        }
    }
  }

  /**
   * Unknown-length bodies stream as `Transfer-Encoding: chunked`. A mid-stream
   * failure aborts iteration at once and closes the connection: the framing is
   * already on the wire, so no error response can follow it.
   */
  def writeChunked(
    response: Response,
    output: OutputStream,
    writeBuffer: WriteBuffer,
    mustClose: Boolean,
  ): Boolean =
    toH1Headers(stripFraming(response.headers.toList)) match {
      case None          =>
        writeError(output, 500, "Internal Server Error")
        false
      case Some(headers) =>
        val preference   =
          H1ModelConversion.connectionPreference(headers) == H1ConnectionPreference.Close
        // Same authoritative-close rule as the encoded path: never emit two
        // Connection headers, never let a handler keep-alive survive close.
        val finalHeaders = if (mustClose || preference) pinClose(headers) else headers
        val head         = responseHead(response.status.code, response.status.text, finalHeaders)
        try {
          writeChunkedBody(output, writeBuffer, head, response.body.toStream)
          !(mustClose || preference)
        } catch {
          case _: WriteAborted => false
          case NonFatal(_)     => false
        }
    }

  /**
   * Streams the head, the chunk frames, and the terminal chunk. The head keeps
   * its own write and flush so response headers never wait for the first body
   * chunk; frames are staged and flushed at a delivery boundary
   * ([[WriteBuffer.flushTo]]) or at the terminal chunk.
   */
  def writeChunkedBody(
    output: OutputStream,
    writeBuffer: WriteBuffer,
    head: Array[Byte],
    body: Stream[Nothing, Byte],
  ): Unit = {
    writeBuffer.reset()
    writeBuffer.append(head)
    writeBuffer.flushTo(output)
    try {
      body.chunked(StreamChunkSize).runForeach { chunk =>
        if (!chunk.isEmpty) {
          frameChunk(writeBuffer, chunk)
          // Short pull: the source needed a fresh read to fill
          // `StreamChunkSize`, so this frame is a delivery boundary and must not
          // wait for the next one. Full pull: more bytes were already buffered,
          // so keep staging until the threshold caps the buffered latency.
          if (chunk.length < StreamChunkSize || writeBuffer.pending >= FlushThreshold)
            writeBuffer.flushTo(output)
        }
      } match {
        case Right(())        => ()
        case Left(impossible) => throw impossible
      }
    } catch {
      case NonFatal(failure) =>
        // The body failed after producing frames: send what was staged so the
        // aborted response keeps the bytes it had already accepted (the same
        // prefix the per-frame writer put on the wire), then abort the
        // connection. A failing socket here is irrelevant — we are closing.
        try writeBuffer.flushTo(output)
        catch { case NonFatal(_) => () }
        throw failure
    }
    writeBuffer.append(TerminalChunk)
    writeBuffer.flushTo(output)
  }

  /** One `size` line, payload and CRLF, staged in the buffer. */
  def frameChunk(writeBuffer: WriteBuffer, chunk: Chunk[Byte]): Unit = {
    writeBuffer.appendHex(chunk.length)
    writeBuffer.append(Crlf)
    writeBuffer.append(chunk.toArray)
    writeBuffer.append(Crlf)
  }

  def writeError(output: OutputStream, code: Int, reason: String): Unit = {
    val body      = reason.getBytes(StandardCharsets.US_ASCII)
    val head      =
      "HTTP/1.1 " + code.toString + " " + reason +
        "\r\nContent-Length: " + body.length.toString +
        "\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\n"
    val headBytes = head.getBytes(StandardCharsets.US_ASCII)
    // One array, one write: the old shape wrote the head and the body
    // separately before flushing.
    val message   = new Array[Byte](headBytes.length + body.length)
    System.arraycopy(headBytes, 0, message, 0, headBytes.length)
    System.arraycopy(body, 0, message, headBytes.length, body.length)
    try {
      output.write(message)
      output.flush()
    } catch {
      case NonFatal(_) => ()
    }
  }

  /**
   * Strips engine-owned framing headers so the wire framing is derived exactly
   * once, downstream. `Trailer` goes too: request trailers are never forwarded
   * and responses never emit them.
   */
  def stripFraming(pairs: List[(String, String)]): List[(String, String)] =
    pairs.filterNot { pair =>
      pair._1.equalsIgnoreCase("content-length") ||
      pair._1.equalsIgnoreCase("transfer-encoding") ||
      pair._1.equalsIgnoreCase("trailer")
    }

  def toH1Headers(pairs: List[(String, String)]): Option[H1Headers] =
    H1ModelConversion.fromFieldPairs(pairs) match {
      case Right(headers) => Some(headers)
      case Left(_)        => None
    }

  private def pinClose(headers: H1Headers): H1Headers =
    H1Headers(
      headers.fields.filterNot(_.name.equalsIgnoreCase("Connection")) :+
        H1Header("Connection", "close"),
    )

  def responseHead(status: Int, reason: String, headers: H1Headers): Array[Byte] = {
    val head = new StringBuilder("HTTP/1.1 " + status.toString + " " + reason + "\r\n")
    headers.fields.foreach { header =>
      head.append(header.name).append(": ").append(header.value).append("\r\n")
    }
    head.append("Transfer-Encoding: chunked\r\n\r\n")
    head.toString.getBytes(StandardCharsets.US_ASCII)
  }
}

/**
 * Per-connection staging buffer for response frames: one reusable array, no
 * per-frame array or `ByteArrayOutputStream` allocation, and no per-frame
 * `write`/`flush` when a frame can be joined with its neighbours.
 *
 * The array grows to fit the largest staged frame and is then reused for the
 * life of the connection, so `capacity` is bounded by the largest frame ever
 * written (≤ [[H1ResponseWriter.FlushThreshold]] + one frame in the common
 * case).
 */
private[http] final class WriteBuffer(initialSize: Int = H1ResponseWriter.FlushThreshold) {

  private var bytes: Array[Byte] = new Array[Byte](math.max(1, initialSize))
  private var count: Int         = 0

  /** Staged bytes not yet written to the stream. */
  def pending: Int = count

  /** Current backing array length, kept for tests and benchmarks. */
  def capacity: Int = bytes.length

  def reset(): Unit = count = 0

  def append(src: Array[Byte]): Unit = append(src, 0, src.length)

  def append(src: Array[Byte], offset: Int, length: Int): Unit =
    if (length > 0) {
      ensureCapacity(length)
      System.arraycopy(src, offset, bytes, count, length)
      count += length
    }

  /** Uppercase hexadecimal chunk size, no zero padding (RFC 9112 7.1). */
  def appendHex(value: Int): Unit = {
    ensureCapacity(9)
    var started = false
    var shift   = 28
    while (shift >= 0) {
      val digit = (value >>> shift) & 0x0f
      if (digit != 0 || started || shift == 0) {
        bytes(count) = H1ResponseWriter.HexDigits(digit)
        count += 1
        started = true
      }
      shift -= 4
    }
  }

  /**
   * Writes the staged bytes with one `write` and flushes, then clears the
   * buffer. A stream failure aborts the response: the framing is already on the
   * wire, so it surfaces as [[H1ResponseWriter.WriteAborted]] and the caller
   * closes the connection without an error response.
   */
  def flushTo(output: OutputStream): Unit =
    if (count > 0) {
      try {
        output.write(bytes, 0, count)
        output.flush()
      } catch {
        case NonFatal(_) => throw new H1ResponseWriter.WriteAborted
      }
      count = 0
    }

  private def ensureCapacity(extra: Int): Unit =
    if (count + extra > bytes.length) {
      var next = bytes.length.toLong
      while (next - count < extra) next = math.min(next * 2L, Int.MaxValue.toLong)
      bytes = java.util.Arrays.copyOf(bytes, next.toInt)
    }
}

private[http] object WriteBuffer {
  def apply(): WriteBuffer = new WriteBuffer()
}
