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

import java.io.EOFException
import java.lang.management.ManagementFactory
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

import scala.collection.mutable

import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern

import zio.http.ResultType.responseAsResult
import zio.http.h2._
import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, HpackDecoder, HpackEncoder}
import zio.http.{
  BindAddress,
  BoundAddress,
  Connector,
  LoomServer,
  Method,
  Protocol,
  Request,
  Response,
  Route,
  Routes,
  handler,
}

/**
 * End-to-end evidence for streaming H2 request bodies: one real `LoomServer`
 * serving `POST /buffered` (a handler that eagerly aggregates via
 * `body.toChunk`) and `POST /stream` (a handler that counts bytes through
 * `body.toStream.runForeach`), driven by a raw window-honouring H2 client that
 * uploads a large body in `maxFrameSize` DATA frames.
 *
 * Request bodies stream by default on every route. Both routes therefore run
 * the same streaming transport; the comparison isolates the cost of eager
 * aggregation versus incremental consumption in the handler. With a declared
 * `Content-Length` above `prefetchThresholdBytes` (64 KiB) the transport does
 * not prefetch either body.
 *
 * It reports, per handler:
 *
 *   - latency p50/p99 over all measured uploads,
 *   - bytes allocated by **all JVM threads** during the upload (the client's
 *     frame bytes are prepared before the measurement window, so the delta is
 *     dominated by the engine's body handling),
 *   - peak heap-sample delta above the post-GC baseline (allocation-pressure
 *     delta in the shared client+server JVM, not a live-heap working-set
 *     proof), sampled every 200us.
 *
 * The expected result is not "streaming is faster": it is that eager
 * aggregation (`toChunk`) makes the heap peak and allocation grow with the body
 * size (the whole 10 MB body is live), while incremental streaming stays at
 * frame granularity.
 *
 * Run it with:
 * {{{
 * JAVA_TOOL_OPTIONS="-Xmx1g" ./mill 'benchmarks.jvm[3.9.0].runMain' \
 *   zio.http.benchmarks.e2e.H2StreamingBodyHarness --bytes 10485760 --iterations 20 --warmup 3
 * }}}
 */
object H2StreamingBodyHarness {

  final case class Config(
    bodyBytes: Int = 10 * 1024 * 1024,
    frameBytes: Int = 16384,
    iterations: Int = 20,
    warmup: Int = 3,
    mode: String = "measure",
  )

  def main(args: Array[String]): Unit = {
    val config = parse(args)
    println(
      s"mode=${config.mode} body=${config.bodyBytes} frame=${config.frameBytes} iterations=${config.iterations} warmup=${config.warmup}",
    )
    println(s"maxHeap=${Runtime.getRuntime.maxMemory / (1024 * 1024)}MB")

    val server = LoomServer(
      Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H2C(),
        maxRequestBodySize = config.bodyBytes.toLong * 2L,
        requestTimeoutMs = 240000L,
        bodyTimeoutMs = 0L,
      ),
    ).serve(routes, Context.empty)

    val port = server.bindings.head.address match {
      case BoundAddress.Tcp(_, value) => value
      case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
    }

    val client = new UploadClient(port)

    try {
      if (config.mode == "bound") runBound(client, config)
      else {
        val body     = Array.tabulate(config.bodyBytes)(i => (i % 251).toByte)
        val buffered = measure(client, "/buffered", body, config)
        val streamed = measure(client, "/stream", body, config)
        report(buffered, streamed)
      }
    } finally {
      client.close()
      server.shutdownAndWait()
    }
  }

  /**
   * Hard heap-bound evidence: upload more bytes than the JVM heap and require
   * the streamed route to complete. The client generates DATA frames from one
   * reusable chunk, so neither side can hold the body.
   */
  private def runBound(client: UploadClient, config: Config): Unit = {
    val baseline = usedHeap()
    val sampler  = new HeapSampler(baseline)
    sampler.start()
    val start    = System.nanoTime()
    val response = client.sendGenerated(nextStreamId(), "/stream", config.bodyBytes, config.frameBytes)
    val latency  = System.nanoTime() - start
    val peak     = sampler.finish()
    require(response == config.bodyBytes.toString, s"unexpected response: $response")
    println(
      f"bound completed: uploaded=${config.bodyBytes}%d bytes, response=$response%s, " +
        f"latency=${latency / 1000000.0}%.2f ms, maxObservedHeapDelta=${peak.toDouble / (1024 * 1024)}%.2f MB, " +
        f"maxHeap=${Runtime.getRuntime.maxMemory / (1024 * 1024)}%d MB",
    )
  }

  private def routes: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/buffered"),
        handler { (req: Request) =>
          responseAsResult(Response.text(req.body.toChunk.length.toString))
        },
      ),
      Route(
        RoutePattern(Method.POST, "/stream"),
        handler { (req: Request) =>
          var read = 0L
          req.body.toStream.runForeach { _ => read += 1L } match {
            case Right(_)         => responseAsResult(Response.text(read.toString))
            case Left(impossible) => throw impossible
          }
        },
      ),
    )

  // ── measurement ──────────────────────────────────────────────────────────

  private final case class Sample(latencyNanos: Long, allocatedBytes: Long, peakHeapBytes: Long)

  private final case class Result(name: String, samples: Vector[Sample]) {
    def p(percentile: Double): Long = {
      val sorted = samples.map(_.latencyNanos).sorted
      val index  = math.min(sorted.length - 1, math.max(0, math.ceil(percentile * sorted.length).toInt - 1))
      sorted(index)
    }
    def medianAllocated: Long       = median(samples.map(_.allocatedBytes))
    def medianPeakHeap: Long        = median(samples.map(_.peakHeapBytes))
    def maxPeakHeap: Long           = samples.map(_.peakHeapBytes).max
  }

  private def measure(client: UploadClient, path: String, body: Array[Byte], config: Config): Result = {
    var i       = 0
    while (i < config.warmup) {
      client.upload(nextStreamId(), path, body, config.frameBytes)
      i += 1
    }
    val samples = Vector.newBuilder[Sample]
    i = 0
    while (i < config.iterations) {
      val streamId    = nextStreamId()
      // Prepare (and encode) the client frames before the measurement window so
      // the client's own 10 MB of wire bytes is not attributed to the engine.
      val prepared    = client.prepare(streamId, path, body, config.frameBytes)
      System.gc()
      Thread.sleep(50L)
      val baseline    = usedHeap()
      val allocBefore = allocatedBytes()
      val sampler     = new HeapSampler(baseline)
      sampler.start()
      val start       = System.nanoTime()
      val response    = client.send(prepared)
      val latency     = System.nanoTime() - start
      val peak        = sampler.finish()
      val allocated   = allocatedBytes() - allocBefore
      require(response == body.length.toString, s"unexpected response on $path: $response")
      samples += Sample(latency, allocated, peak)
      i += 1
    }
    Result(path, samples.result())
  }

  private def report(buffered: Result, streamed: Result): Unit = {
    def mb(bytes: Long): String = f"${bytes.toDouble / (1024.0 * 1024.0)}%.2f"

    println()
    println("| route | p50 (ms) | p99 (ms) | allocated/req | peak heap/req | max peak heap |")
    println("|---|---|---|---|---|---|")
    List(buffered, streamed).foreach { result =>
      println(
        f"| ${result.name}%s | ${result.p(0.50) / 1000000.0}%.2f | ${result.p(0.99) / 1000000.0}%.2f | " +
          f"${mb(result.medianAllocated)}%s MB | ${mb(result.medianPeakHeap)}%s MB | ${mb(result.maxPeakHeap)}%s MB |",
      )
    }
    println()
  }

  private def median(values: Vector[Long]): Long = {
    val sorted = values.sorted
    sorted(sorted.length / 2)
  }

  private val streamIds           = new AtomicLong(1L)
  private def nextStreamId(): Int = {
    val next = streamIds.getAndAdd(2L)
    if (next > Int.MaxValue) throw new IllegalStateException("stream ids exhausted")
    next.toInt
  }

  private def usedHeap(): Long = {
    val runtime = Runtime.getRuntime
    runtime.totalMemory() - runtime.freeMemory()
  }

  private val threadBean =
    ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]

  private def allocatedBytes(): Long =
    if (threadBean.isThreadAllocatedMemorySupported) threadBean.getTotalThreadAllocatedBytes
    else 0L

  private final class HeapSampler(baseline: Long) extends Thread("h2-streaming-heap-sampler") {
    @volatile private var running = true
    @volatile private var peak    = baseline
    setDaemon(true)

    override def run(): Unit =
      while (running) {
        val used = usedHeap()
        if (used > peak) peak = used
        LockSupport.parkNanos(200000L)
      }

    def finish(): Long = {
      running = false
      join(1000L)
      math.max(0L, peak - baseline)
    }
  }

  // ── raw client ───────────────────────────────────────────────────────────

  /** HEADERS plus pre-encoded DATA frames for one upload. */
  private final case class Prepared(headers: Array[Byte], frames: Array[Array[Byte]], payloads: Array[Int])

  private final class UploadClient(port: Int) extends AutoCloseable {
    private val PrefaceBytes =
      "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

    private val socket  = new Socket("127.0.0.1", port)
    socket.setSoTimeout(60000)
    private val out     = socket.getOutputStream
    private val in      = socket.getInputStream
    private var buf     = Chunk.empty[Byte]
    private val encoder = new HpackEncoder()
    private val decoder = new HpackDecoder()

    private val buffered         = mutable.Map.empty[Int, mutable.Queue[Event]]
    private var connectionWindow = H2Settings.DefaultInitialWindowSize
    private val streamWindows    = mutable.Map.empty[Int, Long]
    private var goAway           = Option.empty[(Int, H2Error.Code)]

    handshake()

    def prepare(streamId: Int, path: String, body: Array[Byte], frameBytes: Int): Prepared = {
      val fields  = List(
        HeaderField(":method", "POST"),
        HeaderField(":path", path),
        HeaderField(":scheme", "http"),
        HeaderField(":authority", s"127.0.0.1:$port"),
        HeaderField("content-length", body.length.toString),
      )
      val headers =
        FrameCodec.encode(Headers(streamId, encoder.encode(fields), endStream = false, endHeaders = true)).toArray
      val frames  = Array.newBuilder[Array[Byte]]
      val payload = Array.newBuilder[Int]
      var offset  = 0
      while (offset < body.length) {
        val end = math.min(offset + frameBytes, body.length)
        frames += FrameCodec
          .encode(Data(streamId, Chunk.fromArray(java.util.Arrays.copyOfRange(body, offset, end)), end == body.length))
          .toArray
        payload += (end - offset)
        offset = end
      }
      Prepared(headers, frames.result(), payload.result())
    }

    def upload(streamId: Int, path: String, body: Array[Byte], frameBytes: Int): String = {
      val prepared = prepare(streamId, path, body, frameBytes)
      send(prepared)
    }

    def send(prepared: Prepared): String = {
      // Stream id is embedded in the encoded bytes; decode it from the first
      // frame header (9-byte frame header, last 4 bytes of the high word).
      val streamId = ((prepared.headers(5) & 0x7f) << 24) |
        ((prepared.headers(6) & 0xff) << 16) |
        ((prepared.headers(7) & 0xff) << 8) |
        (prepared.headers(8) & 0xff)
      out.write(prepared.headers)
      out.flush()
      streamWindows.update(streamId, H2Settings.DefaultInitialWindowSize.toLong)

      var index = 0
      while (index < prepared.frames.length) {
        val payload = prepared.payloads(index)
        awaitWindow(streamId, payload)
        out.write(prepared.frames(index))
        out.flush()
        consumeWindow(streamId, payload)
        index += 1
      }
      awaitResponse(streamId)
    }

    /**
     * Uploads `totalBytes` without ever holding them: frames are encoded from
     * one reusable chunk as the window allows. Used for the heap-bound run
     * where the body is larger than the JVM heap.
     */
    def sendGenerated(streamId: Int, path: String, totalBytes: Int, frameBytes: Int): String = {
      val fields = List(
        HeaderField(":method", "POST"),
        HeaderField(":path", path),
        HeaderField(":scheme", "http"),
        HeaderField(":authority", s"127.0.0.1:$port"),
        HeaderField("content-length", totalBytes.toString),
      )
      sendRaw(
        FrameCodec.encode(Headers(streamId, encoder.encode(fields), endStream = false, endHeaders = true)).toArray,
      )
      streamWindows.update(streamId, H2Settings.DefaultInitialWindowSize.toLong)

      val chunk = new Array[Byte](frameBytes)
      java.util.Arrays.fill(chunk, 0x41.toByte)
      var sent  = 0
      while (sent < totalBytes) {
        val size = math.min(frameBytes, totalBytes - sent)
        val end  = sent + size == totalBytes
        val data =
          if (size == frameBytes) Chunk.fromArray(chunk) else Chunk.fromArray(java.util.Arrays.copyOf(chunk, size))
        awaitWindow(streamId, size)
        sendRaw(FrameCodec.encode(Data(streamId, data, end)).toArray)
        consumeWindow(streamId, size)
        sent += size
      }
      awaitResponse(streamId)
    }

    private def awaitWindow(streamId: Int, payload: Int): Unit =
      while (connectionWindow < payload || streamWindows.getOrElse(streamId, 0L) < payload) {
        if (!pumpOne(streamId)) throw new AssertionError("Stream closed while uploading: " + goAway)
      }

    private def consumeWindow(streamId: Int, payload: Int): Unit = {
      connectionWindow -= payload.toLong
      streamWindows.update(streamId, streamWindows.getOrElse(streamId, 0L) - payload.toLong)
    }

    def close(): Unit =
      try socket.close()
      catch { case _: java.io.IOException => () }

    private def awaitResponse(streamId: Int): String = {
      val body = new java.io.ByteArrayOutputStream()
      var done = false
      while (!done) {
        nextEvent(streamId) match {
          case Event.Headers(_, end) => done = end
          case Event.Data(data, end) =>
            body.write(data.toArray)
            done = end
          case Event.Reset(code)     => throw new AssertionError("Stream reset: " + code)
          case Event.GoAway(code)    => throw new AssertionError("Connection failed: " + code)
        }
      }
      body.toString(StandardCharsets.UTF_8)
    }

    private def nextEvent(streamId: Int): Event = {
      val queue = buffered.get(streamId)
      if (queue.exists(_.nonEmpty)) return queue.get.dequeue()
      while (true) {
        pumpOne(streamId)
        val next = buffered.get(streamId)
        if (next.exists(_.nonEmpty)) return next.get.dequeue()
      }
      throw new AssertionError("unreachable")
    }

    /** Reads one frame; returns false when the stream/connection is gone. */
    private def pumpOne(streamId: Int): Boolean =
      readFrame() match {
        case Settings(false, _)               =>
          sendRaw(FrameCodec.encode(Settings(ack = true, Nil)).toArray)
          true
        case Settings(true, _)                => true
        case WindowUpdate(id, increment)      =>
          if (id == 0) connectionWindow += increment.toLong
          else
            streamWindows.update(
              id,
              streamWindows.getOrElse(id, H2Settings.DefaultInitialWindowSize.toLong) + increment.toLong,
            )
          true
        case rst: RstStream                   =>
          enqueue(rst.streamId, Event.Reset(rst.errorCode))
          rst.streamId != streamId
        case GoAway(lastStreamId, code, _)    =>
          goAway = Some((lastStreamId, code))
          enqueue(streamId, Event.GoAway(code))
          false
        case Headers(id, block, end, _, _, _) =>
          val fields = decoder.decode(block) match {
            case Right(decoded) => decoded
            case Left(error)    => throw new AssertionError("HPACK decode: " + error)
          }
          enqueue(id, Event.Headers(fields, end))
          true
        case Data(id, data, end, _)           =>
          enqueue(id, Event.Data(data, end))
          true
        case _                                => true
      }

    private def enqueue(streamId: Int, event: Event): Unit =
      buffered.getOrElseUpdate(streamId, mutable.Queue.empty).enqueue(event)

    private def sendRaw(bytes: Array[Byte]): Unit = {
      out.write(bytes)
      out.flush()
    }

    private def readFrame(): H2Frame = {
      while (true) {
        FrameCodec.decode(buf) match {
          case Right((frame, rest))           =>
            buf = rest
            return frame
          case Left(H2Error.InsufficientData) =>
            val tmp  = new Array[Byte](16384)
            val read = in.read(tmp)
            if (read < 0) throw new EOFException("Connection closed")
            buf = buf ++ Chunk.fromArray(java.util.Arrays.copyOf(tmp, read))
          case Left(error)                    =>
            throw new AssertionError("Frame decode error: " + error)
        }
      }
      throw new AssertionError("unreachable")
    }

    private def handshake(): Unit = {
      out.write(PrefaceBytes)
      out.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
      out.flush()
      var done = false
      while (!done) {
        readFrame() match {
          case Settings(false, _) => sendRaw(FrameCodec.encode(Settings(ack = true, Nil)).toArray)
          case Settings(true, _)  => done = true
          case _                  => ()
        }
      }
    }
  }

  private sealed trait Event
  private object Event {
    final case class Headers(fields: List[HeaderField], endStream: Boolean) extends Event
    final case class Data(data: Chunk[Byte], endStream: Boolean)            extends Event
    final case class Reset(code: H2Error.Code)                              extends Event
    final case class GoAway(code: H2Error.Code)                             extends Event
  }

  private def parse(args: Array[String]): Config = {
    var config = Config()
    var i      = 0
    while (i < args.length) {
      args(i) match {
        case "--bytes"      => config = config.copy(bodyBytes = args(i + 1).toInt); i += 2
        case "--frame"      => config = config.copy(frameBytes = args(i + 1).toInt); i += 2
        case "--iterations" => config = config.copy(iterations = args(i + 1).toInt); i += 2
        case "--warmup"     => config = config.copy(warmup = args(i + 1).toInt); i += 2
        case "--mode"       => config = config.copy(mode = args(i + 1)); i += 2
        case other          => throw new IllegalArgumentException("Unknown argument: " + other)
      }
    }
    config
  }
}
