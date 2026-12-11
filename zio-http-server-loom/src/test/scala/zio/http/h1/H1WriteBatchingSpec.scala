package zio.http.h1

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream
import zio.blocks.streams.io.Reader
import zio.test._

import zio.http.{Body, Headers, Method, Response, Status}

/**
 * Wire and syscall-shape tests for [[H1ResponseWriter]].
 *
 * Every response is driven through a counting `OutputStream`, so the assertions
 * are on exactly what the socket would see: the bytes (identical to the
 * pre-batching writer, which the `perFrame` reference reproduces) and the
 * number of `write`/`flush` calls (strictly fewer once a chunked response has
 * more than one chunk).
 */
object H1WriteBatchingSpec extends ZIOSpecDefault {

  private val ChunkSize = H1ResponseWriter.StreamChunkSize

  private val TerminalChunk = "0\r\n\r\n"

  /**
   * Counting sink: one `write` call per `OutputStream.write` invocation (the
   * old chunk writer used four per chunk: size line, payload, CR, LF) and one
   * `flush` per `flush`. `failOnWrite` fails a chosen write, which models a
   * socket dying mid-response.
   */
  private final class CountingOutput extends OutputStream {
    private val captured = new ByteArrayOutputStream()

    var writes: Int  = 0
    var flushes: Int = 0

    /** 1-based index of the write that throws; -1 never fails. */
    var failOnWrite: Int = -1

    def bytes: Array[Byte] = captured.toByteArray

    def text: String = new String(bytes, StandardCharsets.ISO_8859_1)

    def calls: Int = writes + flushes

    override def write(b: Int): Unit = {
      beforeWrite()
      captured.write(b)
    }

    override def write(src: Array[Byte], offset: Int, length: Int): Unit = {
      beforeWrite()
      captured.write(src, offset, length)
    }

    override def flush(): Unit = flushes += 1

    private def beforeWrite(): Unit = {
      writes += 1
      if (failOnWrite >= 0 && writes == failOnWrite) throw new IOException("connection reset by peer")
    }
  }

  /**
   * A sync source that hands out exactly one stored chunk per pull, so
   * `chunked(StreamChunkSize)` produces one wire chunk per entry instead of
   * coalescing the whole body.
   */
  private final class FixedChunksReader(chunks: Array[Array[Byte]]) extends Reader.SyncReader[Byte] {
    private var index  = 0
    private var offset = 0
    private var closed = false

    override def close(): Unit     = closed = true
    override def isClosed: Boolean = closed || index >= chunks.length

    override def read[A >: Byte](sentinel: A): A =
      if (isClosed) sentinel
      else {
        val chunk = chunks(index)
        if (offset >= chunk.length) {
          index += 1
          offset = 0
          read(sentinel)
        } else {
          val byte = chunk(offset)
          offset += 1
          byte.asInstanceOf[A]
        }
      }

    override def readN[A >: Byte](n: Int): Chunk[A] =
      if (isClosed || n <= 0) Chunk.empty
      else {
        val chunk = chunks(index)
        val take  = math.min(n, chunk.length - offset)
        val out   = Chunk.fromArray(java.util.Arrays.copyOfRange(chunk, offset, offset + take))
        offset += take
        if (offset >= chunk.length) {
          index += 1
          offset = 0
        }
        out.asInstanceOf[Chunk[A]]
      }
  }

  /**
   * A source that dies mid-body: it hands out one chunk and then fails.
   */
  private final class FailingReader(chunk: Array[Byte]) extends Reader.SyncReader[Byte] {
    private var pulled = false
    private var closed = false

    override def close(): Unit     = closed = true
    override def isClosed: Boolean = closed

    override def read[A >: Byte](sentinel: A): A =
      readN[Byte](1).headOption match {
        case Some(byte) => byte.asInstanceOf[A]
        case None       => sentinel
      }

    override def readN[A >: Byte](n: Int): Chunk[A] =
      if (closed || n <= 0) Chunk.empty
      else if (!pulled) {
        pulled = true
        Chunk.fromArray(chunk.clone()).asInstanceOf[Chunk[A]]
      } else throw new IllegalStateException("body source died mid-stream")
  }

  private def getRequest(connection: String = null): H1Request = H1Request(
    "GET",
    "/",
    if (connection == null) H1Headers.Empty else H1Headers(List(H1Header("Connection", connection))),
    Chunk.empty,
    H1BodyFraming.Empty,
    H1Headers.Empty,
  )

  private def chunkedResponse(chunks: List[Array[Byte]]): Response =
    Response(
      Status.Ok,
      Headers("content-type" -> "text/plain"),
      Body.fromStream(Stream.fromReader[Nothing, Byte](new FixedChunksReader(chunks.toArray): Reader[Byte])),
    )

  /**
   * The pre-batching chunk writer, byte for byte: head as its own write+flush,
   * then `write(size)`, `write(payload)`, `write('\r')`, `write('\n')`,
   * `flush()` per chunk, then the terminal chunk as its own write+flush.
   */
  private def writePerFrame(
    out: CountingOutput,
    status: Int,
    reason: String,
    headers: H1Headers,
    chunks: List[Chunk[Byte]],
  ): Unit = {
    out.write(H1ResponseWriter.responseHead(status, reason, headers))
    out.flush()
    chunks.foreach { chunk =>
      val sizeLine = Integer.toHexString(chunk.length).toUpperCase(Locale.ROOT) + "\r\n"
      out.write(sizeLine.getBytes(StandardCharsets.US_ASCII))
      out.write(chunk.toArray)
      out.write('\r')
      out.write('\n')
      out.flush()
    }
    out.write(TerminalChunk.getBytes(StandardCharsets.US_ASCII))
    out.flush()
  }

  private def expectedChunkedHead(response: Response): H1Headers =
    H1ResponseWriter
      .toH1Headers(H1ResponseWriter.stripFraming(response.headers.toList))
      .getOrElse(throw new AssertionError("chunked response headers are not encodable"))

  /** Drives `response` through the writer under test. */
  private def write(response: Response, out: CountingOutput, connection: String = null): Boolean = {
    val buffer = new WriteBuffer()
    H1ResponseWriter.writeResponse(Method.GET, getRequest(connection), response, out, buffer)
  }

  private def writeHead(response: Response, out: CountingOutput): Boolean = {
    val buffer = new WriteBuffer()
    H1ResponseWriter.writeResponse(Method.HEAD, getRequest(), response, out, buffer)
  }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1WriteBatchingSpec")(
      suite("materialized bodies")(
        test("a known-length body goes out as one write with head and body together") {
          val out      = new CountingOutput()
          val keepOpen = write(Response(Status.Ok, body = Body.fromString("ok")), out)
          assertTrue(
            keepOpen,
            out.writes == 1,
            out.flushes == 1,
            out.text == "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok",
          )
        },
        test("a known-length empty body still goes out as one write") {
          val out      = new CountingOutput()
          val keepOpen = write(Response(Status.Ok, body = Body.fromChunk(Chunk.empty[Byte])), out)
          assertTrue(
            keepOpen,
            out.writes == 1,
            out.flushes == 1,
            out.text == "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n",
          )
        },
      ),
      suite("bodyless responses")(
        test("HEAD advertises the representation length and writes no body bytes") {
          val out      = new CountingOutput()
          val keepOpen = writeHead(Response(Status.Ok, body = Body.fromString("ok")), out)
          assertTrue(
            keepOpen,
            out.writes == 1,
            out.flushes == 1,
            out.text == "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\n",
          )
        },
        test("204 and 304 carry no body and no Content-Length") {
          val noContent   = new CountingOutput()
          val notModified = new CountingOutput()
          val first       = write(Response(Status.NoContent, body = Body.fromString("ignored")), noContent)
          val second      = write(Response(Status.NotModified, body = Body.fromString("ignored")), notModified)
          assertTrue(
            first,
            second,
            noContent.writes == 1,
            noContent.text == "HTTP/1.1 204 No Content\r\n\r\n",
            notModified.writes == 1,
            notModified.text == "HTTP/1.1 304 Not Modified\r\n\r\n",
          )
        },
      ),
      suite("chunked responses")(
        test("multi-chunk bytes match the per-frame path and use fewer write calls") {
          val chunks   = List.tabulate(5)(index => ("chunk-" + index.toString).getBytes(StandardCharsets.US_ASCII))
          val response = chunkedResponse(chunks)
          val expected = new CountingOutput()
          val actual   = new CountingOutput()
          writePerFrame(expected, 200, "OK", expectedChunkedHead(response), chunks.map(Chunk.fromArray))
          val keepOpen = write(response, actual)
          assertTrue(
            keepOpen,
            actual.text == expected.text,
            actual.text.endsWith(TerminalChunk),
            actual.text.contains("\r\n7\r\nchunk-0\r\n"),
            // 5 chunks: head + 5 frames + terminal, one write per flush.
            actual.writes == 7,
            actual.flushes == 7,
            // The per-frame path wrote size, payload, CR and LF per chunk.
            expected.writes == 22,
            expected.flushes == 7,
            actual.calls < expected.calls,
          )
        },
        test("a full-chunk source stages several frames per write") {
          val chunks   = List.fill(8)(new Array[Byte](ChunkSize))
          val response = chunkedResponse(chunks)
          val expected = new CountingOutput()
          val actual   = new CountingOutput()
          writePerFrame(expected, 200, "OK", expectedChunkedHead(response), chunks.map(Chunk.fromArray))
          val keepOpen = write(response, actual)
          // Head, 4 threshold flushes (one per two 16 KB frames), terminal.
          assertTrue(
            keepOpen,
            actual.text == expected.text,
            actual.text.endsWith(TerminalChunk),
            actual.writes == 6,
            actual.flushes == 6,
            expected.writes == 34,
            expected.flushes == 10,
            actual.calls < expected.calls,
          )
        },
        test("staging stays bounded by the flush threshold for full frames") {
          val response = chunkedResponse(List.fill(8)(new Array[Byte](ChunkSize)))
          val out      = new CountingOutput()
          val buffer   = new WriteBuffer()
          H1ResponseWriter.writeResponse(Method.GET, getRequest(), response, out, buffer)
          assertTrue(buffer.pending == 0, buffer.capacity <= 2 * H1ResponseWriter.FlushThreshold)
        },
        test("an empty unknown-length body frames only head and terminal chunk") {
          val out      = new CountingOutput()
          val keepOpen = write(chunkedResponse(Nil), out)
          assertTrue(
            keepOpen,
            out.writes == 2,
            out.flushes == 2,
            out.text.endsWith("\r\n\r\n" + TerminalChunk),
          )
        },
        test("a request Connection: close pins one close header on the chunked response") {
          val out      = new CountingOutput()
          val keepOpen = write(chunkedResponse(List("abc".getBytes(StandardCharsets.US_ASCII))), out, "close")
          assertTrue(
            !keepOpen,
            out.text.contains("\r\nConnection: close\r\n"),
            out.text.sliding("Connection:".length).count(_ == "Connection:") == 1,
          )
        },
        test("a handler Connection: close header is preserved on the chunked response") {
          val out      = new CountingOutput()
          val response = Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "connection" -> "close"),
            Body.fromStream(
              Stream.fromReader[Nothing, Byte](new FixedChunksReader(Array("abc".getBytes)): Reader[Byte]),
            ),
          )
          val keepOpen = write(response, out)
          assertTrue(
            !keepOpen,
            out.text.contains("\r\nConnection: close\r\n"),
            out.text.sliding("Connection:".length).count(_ == "Connection:") == 1,
          )
        },
      ),
      suite("mid-stream aborts")(
        test("a chunk write failure closes without writing an error response") {
          val chunks   = List.fill(4)("abc".getBytes(StandardCharsets.US_ASCII))
          val response = chunkedResponse(chunks)
          val oracle   = new CountingOutput()
          writePerFrame(oracle, 200, "OK", expectedChunkedHead(response), chunks.map(Chunk.fromArray))

          val out = new CountingOutput()
          out.failOnWrite = 3 // head is write 1, the first chunk frame is write 2
          val keepOpen = write(response, out)
          assertTrue(
            !keepOpen,
            !out.text.contains("500"),
            oracle.text.startsWith(out.text),
            out.text.startsWith("HTTP/1.1 200 OK\r\n"),
          )
        },
        test("a materialized write failure closes without writing an error response") {
          val out      = new CountingOutput()
          out.failOnWrite = 1
          val keepOpen = write(Response(Status.Ok, body = Body.fromString("ok")), out)
          assertTrue(!keepOpen, out.text.isEmpty, out.writes == 1)
        },
        test("a failed flush of the terminal chunk closes without an error response") {
          val chunks   = List.fill(4)("abc".getBytes(StandardCharsets.US_ASCII))
          val response = chunkedResponse(chunks)
          val out      = new CountingOutput()
          out.failOnWrite = 6 // head + 4 frames + terminal
          val keepOpen = write(response, out)
          assertTrue(
            !keepOpen,
            !out.text.contains("500"),
            out.text.startsWith("HTTP/1.1 200 OK\r\n"),
            !out.text.contains(TerminalChunk),
          )
        },
        test("a body source that dies mid-stream closes without an error response") {
          val out      = new CountingOutput()
          val response = Response(
            Status.Ok,
            Headers("content-type" -> "text/plain"),
            Body.fromStream(
              Stream.fromReader[Nothing, Byte](
                new FailingReader("abc".getBytes(StandardCharsets.US_ASCII)): Reader[Byte],
              ),
            ),
          )
          val keepOpen = write(response, out)
          assertTrue(
            !keepOpen,
            !out.text.contains("500"),
            out.text.startsWith("HTTP/1.1 200 OK\r\n"),
            out.text.contains("\r\n3\r\nabc\r\n"),
            !out.text.contains(TerminalChunk),
          )
        },
      ),
    )
}
