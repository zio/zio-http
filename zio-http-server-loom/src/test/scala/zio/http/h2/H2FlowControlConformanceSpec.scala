package zio.http.h2

import java.io.{EOFException, IOException, InputStream, OutputStream, PipedInputStream, PipedOutputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicReference, AtomicLong}

import scala.collection.mutable

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.mux.MuxStream
import zio.blocks.streams.Stream
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, HpackDecoder, HpackEncoder}
import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
  DefectHandler,
  Handler,
  Method,
  Request,
  Response,
  Route,
  Routes,
  ServerHandle,
  Status,
  handler,
}

/**
 * Flow-control conformance cells that the shipped suites did not cover:
 *
 *   1. the 1 MiB connection receive ceiling wins over many live streams;
 *   2. a completed stream id cannot be reused;
 *   3. a slow consumer parks at its own window while a sibling upload runs;
 *   4. the machine's reset drop path returns the credit it charged (DATA after
 *      END_STREAM), proven over a real `H2Connection`;
 *   5. four concurrent uploads share one connection's credit (H2_LOAD_FULL
 *      only: the wire-level companion of `H2ReceiveConcurrencySpec`, which owns
 *      the invariant in CI);
 *   6. 2 GiB of sequential receive credit neither decays nor overflows
 *      (H2_LOAD_FULL only: load evidence, not a CI gate).
 *
 * Every cell can fail for the bug it claims: the raw clients below honour the
 * server's windows or deliberately exercise the point where a naive receiver
 * would stall, and the assertions are byte/frame-exact.
 */
object H2FlowControlConformanceSpec extends ZIOSpecDefault {

  private val KiB = 1024
  private val MiB = 1024 * KiB

  private val RoutesUnderTest: Routes[Any] =
    Routes(
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
      Route(
        RoutePattern(Method.POST, "/count"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2FlowControlConformanceSpec")(
      test("sixteen live streams cannot spend past the 1 MiB connection ceiling") {
        directConnectionCell()
      } @@ TestAspect.timeout(60.seconds),
      test("a completed stream id cannot be reused: pinned behaviour is a clean connection close") {
        withServer(RoutesUnderTest) { port =>
          ZIO.attemptBlocking {
            val client = new H2RawWindowClient(port)
            try {
              val first  = client.get("/", streamId = 1)
              // Reuse the closed id with a fresh HEADERS block. The frozen
              // H2ConnectionSpec pins this as a protocol error that closes the
              // connection (the id is consumed; openStream rejects <= highest).
              client.sendUncheckedHeaders("GET", "/", streamId = 1, endStream = true)
              client.readUntilQuiet(500)
              val reused =
                try client.get("/", streamId = 3)
                catch { case _: IOException => H2RawWindowClient.UploadOutcome(0, Chunk.empty, completed = false) }

              println(
                s"[H2FlowControlConformanceSpec] reuse first=${first.status}/${first.completed} " +
                  s"reusedCompleted=${reused.completed} goAway=${client.goAway} resets=${client.resets}",
              )
              // Pinned behaviour (frozen H2ConnectionSpec, "out-of-order (lower)
              // stream ID causes protocol error"): the server closes the
              // connection without a GOAWAY frame. What must never happen is a
              // second response for the reused id or a live connection.
              assertTrue(
                first.completed,
                first.status == 200,
                !reused.completed,
                client.goAway.isEmpty,
                client.resets.isEmpty,
              )
            } finally client.close()
          }
        }
      } @@ TestAspect.timeout(30.seconds),
      test("a slow consumer parks at 64 KiB while a sibling uploads 1 MiB, then completes on release") {
        val release = new CountDownLatch(1)
        withServer(slowRoutes(release)) { port =>
          ZIO.attemptBlocking {
            val client = new StreamingClient(port)
            try {
              client.sendGet("/slow", streamId = 1)
              client.awaitSlowAtWindow(window = 32768L, timeoutMs = 10000L)
              val parked = client.responseBytes(1)

              // Sibling upload while stream 1 is parked: must complete without
              // touching the slow stream's window.
              client.upload("/count", Array.fill[Byte](MiB)(0x42.toByte), streamId = 3)
              val siblingStatus = client.responseStatus(3)
              val parkedDuring  = client.responseBytes(1)

              release.countDown()
              // Release the consumer too: a large credit resumes the parked
              // stream and the remaining body arrives.
              client.sendWindowUpdate(1, MiB)
              client.sendWindowUpdate(0, MiB)
              client.awaitEnd(1, timeoutMs = 20000L)
              val finalBytes = client.responseBytes(1)

              println(
                s"[H2FlowControlConformanceSpec] slow parked=$parked during=$parkedDuring final=$finalBytes " +
                  s"siblingStatus=$siblingStatus resets=${client.resetsList} goAway=${client.goAway}",
              )
              assertTrue(
                // The transport sends whole maxFrameSize chunks; 65535 bytes of
                // window fit three 16 KiB chunks (49152) but not a fourth, so
                // the writer parks with the stream window still positive and
                // the handler already past 32 KiB.
                parked >= 32768L,
                parked < 65536L,
                parkedDuring == parked,
                siblingStatus == 200,
                finalBytes == MiB.toLong,
                client.resetsList.isEmpty,
                client.goAway.isEmpty,
              )
            } finally {
              release.countDown()
              client.close()
            }
          }
        }
      } @@ TestAspect.timeout(90.seconds),
      test("2 GiB of sequential 1 MiB uploads: no window decay, no increment overflow, bounded WU bytes") {
        withServer(RoutesUnderTest) { port =>
          ZIO.attemptBlocking {
            val uploads = 2048
            val body    = Array.fill[Byte](MiB)(0x43.toByte)
            val client  = new SlicedH2Client(port, sliceBytes = 16384)
            try {
              var index       = 0
              var streamId    = 1
              var totalBytes  = 0L
              var wuFrames    = 0
              var wuBytes     = 0L
              var failures    = List.empty[String]
              val started     = java.lang.System.nanoTime()
              while (index < uploads) {
                val outcome   = client.upload("/count", body, streamId)
                if (!outcome.completed || outcome.status != 200 || outcome.bodyText != MiB.toString)
                  failures ::= s"stream $streamId -> status=${outcome.status} completed=${outcome.completed}"
                totalBytes += MiB
                val streamWus = client.windowUpdatesFor(streamId)
                wuFrames += streamWus.length
                wuBytes += streamWus.foldLeft(0L)(_ + _.toLong)
                if (streamWus.exists(increment => increment <= 0 || increment.toLong > Int.MaxValue.toLong))
                  failures ::= s"stream $streamId had an invalid increment"
                streamId += 2
                index += 1
              }
              val elapsedMs   = (java.lang.System.nanoTime() - started) / 1000000L
              val dataFrames  = client.dataFramesSent
              val wuWireBytes = wuFrames.toLong * 9L
              println(
                s"[H2FlowControlConformanceSpec] cumulative uploads=$uploads bytes=$totalBytes " +
                  s"dataFrames=$dataFrames streamWuFrames=$wuFrames streamWuBytes=$wuBytes " +
                  s"wuWireBytes=$wuWireBytes elapsedMs=$elapsedMs failures=${failures.take(3)}",
              )
              assertTrue(
                failures.isEmpty,
                client.resets.isEmpty,
                client.goAway.isEmpty,
                totalBytes == uploads.toLong * MiB,
                // WU *bytes actually credited back* mirrors the body by design
                // (that is how a window is refilled); the flood bound is the
                // number of WU frames on the wire, each 9 bytes.
                wuWireBytes <= totalBytes / 1000L,
                wuFrames <= uploads * 32,
                wuBytes >= totalBytes - uploads.toLong * 32768L,
              )
            } finally client.close()
          }
        }
        // 2 GiB of loopback uploads is load evidence, not a regression gate:
        // it costs minutes, so it only runs when H2_LOAD_FULL is set.
      } @@ TestAspect.timeout(900.seconds) @@ TestAspect.ifEnvSet("H2_LOAD_FULL"),
      test("four concurrent 256 KiB uploads complete on one connection: 200s, no resets, no GOAWAY") {
        withServer(RoutesUnderTest) { port =>
          ZIO.attemptBlocking {
            val streams = List(1, 3, 5, 7)
            val body    = Array.fill[Byte](256 * KiB)(0x44.toByte)
            val client  = new SlicedH2Client(port, sliceBytes = 16384)
            try {
              val started   = java.lang.System.nanoTime()
              val outcomes  = client.uploadMany("/count", body, streams)
              val elapsedMs = (java.lang.System.nanoTime() - started) / 1000000L
              println(
                s"[H2FlowControlConformanceSpec] concurrent streams=${streams.length} bodyBytesEach=${body.length} " +
                  s"totalBytes=${body.length.toLong * streams.length} dataFrames=${client.dataFramesSent} " +
                  s"statuses=${streams.map(id => outcomes.get(id).map(_.status))} " +
                  s"resets=${client.resets} goAway=${client.goAway} elapsedMs=$elapsedMs",
              )
              assertTrue(
                // 4 x 256 KiB is 1 MiB: past the 64 KiB connection window, so
                // every stream has to be credited while its siblings are live.
                streams.forall(id => outcomes.get(id).exists(outcome => outcome.completed && outcome.status == 200)),
                streams.forall(id => outcomes.get(id).exists(_.bodyText == body.length.toString)),
                client.resets.isEmpty,
                client.goAway.isEmpty,
                // Generous bound: a regression to serialised streams or a
                // connection-window stall shows up as seconds, not milliseconds.
                elapsedMs < 30000L,
              )
            } finally client.close()
          }
        }
        // Gated with the 8 x 1 MiB cell: its value is wire-level evidence, not a
        // regression gate. The multi-stream window bookkeeping in
        // `SlicedH2Client.uploadMany` is timing-sensitive (a starved round-robin
        // can park a stream until the 10 s request-body deadline on a slow
        // runner), so on small CI machines it flakes for reasons that say nothing
        // about the server. The ungated `H2ReceiveConcurrencySpec` owns the
        // concurrency invariant deterministically.
      } @@ TestAspect.timeout(60.seconds) @@ TestAspect.ifEnvSet("H2_LOAD_FULL"),
      test("DATA after END_STREAM returns the dropped frame's connection credit") {
        resetDropCreditCell()
      } @@ TestAspect.timeout(60.seconds),
    ) @@ sequential

  // ─── cell 1: direct connection, no handler dequeue ────────────────────────

  /**
   * Drives a real `H2Connection` over pipes with an `onStream` that answers
   * bodyless requests but never dequeues the upload streams. That is the only
   * deterministic way to reach the 1 MiB connection ceiling: the production
   * transport dequeues request DATA eagerly, so a live server credits it back
   * before an overrun can accumulate.
   */
  private def directConnectionCell(): ZIO[Any, Throwable, TestResult] =
    ZIO.attemptBlocking {
      val failure    = new AtomicReference[Throwable](null)
      val finished   = new CountDownLatch(1)
      val flow       = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
      val listener   = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress)
      val encoder    = new HpackEncoder()
      val resEncoder = new HpackEncoder()

      val runner = Thread
        .ofVirtual()
        .start(() => {
          var serverSocket: java.net.Socket = null
          try {
            serverSocket = listener.accept()
            val connection = new H2Connection(
              serverSocket.getInputStream,
              serverSocket.getOutputStream,
              maxConcurrentStreams = 64,
              flowController = flow,
            )
            connection.run { stream =>
              // Siblings 1 and 3 are the bodyless GETs that must complete before
              // the violation. Every other stream is an upload whose DATA is
              // deliberately never dequeued, so the connection window accumulates.
              if (stream.id == 1 || stream.id == 3) {
                var received: Any = null
                while (received == null) {
                  Thread.onSpinWait()
                  received = stream.receive()
                }
                connection.writeHeadersDirect(
                  stream,
                  Headers(
                    stream.id,
                    resEncoder.encode(List(HeaderField(":status", "200"))),
                    endStream = true,
                    endHeaders = true,
                  ),
                )
              }
            }
          } catch { case t: Throwable => failure.set(t) }
          finally {
            if (serverSocket != null)
              try serverSocket.close()
              catch { case _: IOException => () }
            try listener.close()
            catch { case _: IOException => () }
            finished.countDown()
          }
        })

      val socket   = new java.net.Socket("127.0.0.1", listener.getLocalPort)
      socket.setSoTimeout(20000)
      val toServer = socket.getOutputStream
      val reader   = new FrameReader(socket.getInputStream)
      try {
        toServer.write(ClientPreface)
        toServer.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
        toServer.flush()
        // Server SETTINGS then its SETTINGS ACK.
        val first  = reader.read()
        val second = reader.read()
        assertTrue(first.isInstanceOf[Settings], second.isInstanceOf[Settings])

        def headers(streamId: Int, endStream: Boolean): Headers =
          Headers(
            streamId,
            encoder.encode(
              List(
                HeaderField(":method", "GET"),
                HeaderField(":path", "/"),
                HeaderField(":scheme", "http"),
                HeaderField(":authority", "127.0.0.1"),
              ),
            ),
            endStream = endStream,
            endHeaders = true,
          )

        // Siblings complete before the violation.
        toServer.write(FrameCodec.encode(headers(1, endStream = true)).toArray)
        toServer.write(FrameCodec.encode(headers(3, endStream = true)).toArray)
        toServer.flush()
        val siblingDecoder = new HpackDecoder()
        var siblings       = 0
        var guard          = 0
        while (siblings < 2 && guard < 100) {
          reader.read() match {
            case h: Headers =>
              val fields = siblingDecoder.decode(h.headerBlock).toOption.getOrElse(Nil)
              if (fields.exists(field => field.name == ":status" && field.value == "200")) siblings += 1
            case _          => ()
          }
          guard += 1
        }

        // 16 streams, 65532 bytes each (four 16383-byte DATA frames) - all
        // inside the advertised 65535 stream window, 1 048 512 bytes total.
        val frameBytes = Array.fill[Byte](16383)(0x41.toByte)
        var streamId   = 5
        var open       = 0
        while (open < 16) {
          toServer.write(FrameCodec.encode(headers(streamId, endStream = false)).toArray)
          var f = 0
          while (f < 4) {
            toServer.write(FrameCodec.encode(Data(streamId, Chunk.fromArray(frameBytes), endStream = false)).toArray)
            f += 1
          }
          streamId += 2
          open += 1
        }
        toServer.flush()
        // Only 64 connection bytes remain; this frame crosses the 1 MiB
        // ceiling (and, incidentally, the stream window).
        toServer.write(FrameCodec.encode(Data(5, Chunk.fromArray(frameBytes), endStream = false)).toArray)
        toServer.flush()

        var goAway: Option[H2Error.Code] = None
        var resets                       = List.empty[(Int, H2Error.Code)]
        var seen                         = List.empty[String]
        var eof                          = false
        val deadline                     = java.lang.System.currentTimeMillis() + 10000L
        while (goAway.isEmpty && !eof && java.lang.System.currentTimeMillis() < deadline) {
          try {
            val frame = reader.read()
            seen ::= frame.getClass.getSimpleName
            frame match {
              case g: GoAway    => goAway = Some(g.errorCode)
              case r: RstStream => resets ::= ((r.streamId, r.errorCode))
              case _            => ()
            }
          } catch { case _: EOFException | _: IOException => eof = true }
        }
        val failureText = Option(failure.get()).map(t => t.getClass.getSimpleName + ": " + t.getMessage)
        // A connection error must also close the transport, not just warn.
        val closeDeadline                = java.lang.System.currentTimeMillis() + 3000L
        while (!eof && java.lang.System.currentTimeMillis() < closeDeadline) {
          try reader.read()
          catch { case _: EOFException | _: IOException => eof = true }
        }
        println(
          s"[H2FlowControlConformanceSpec] connection-window siblings=$siblings goAway=$goAway resets=$resets " +
            s"eof=$eof failure=$failureText connWindow=${flow.connectionReceiveWindow} " +
            s"dequeued=${flow.totalDequeuedBytes} pending=${flow.pendingConnectionCreditBytes} seen=$seen",
        )
        assertTrue(
          siblings == 2,
          goAway.contains(H2Error.Code.FLOW_CONTROL_ERROR),
          eof,
          failure.get() == null,
        )
      } finally {
        try socket.close()
        catch { case _: IOException => () }
        try listener.close()
        catch { case _: IOException => () }
        runner.join(5000L)
        try toServer.close()
        catch { case _: IOException => () }
      }
    }

  private val ClientPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

  // ─── cell 5: the machine's reset drop path returns the charged credit ─────

  /**
   * Drives a real `H2Connection` over a socket and makes the machine drop two
   * DATA frames on its `Out.ResetStream` branch: each frame arrives after the
   * peer's END_STREAM, so `H2StreamMachine` answers `STREAM_CLOSED` and
   * `deliverOpenedFrame` never queues it.
   *
   * Both frames were charged to the receive windows by `chargeInboundData`
   * *before* the machine saw them, so the drop path owes the connection credit
   * back (`accountUndelivered`). Two 16384-byte frames are exactly one
   * connection credit threshold (32768 bytes), which makes a missing true-up
   * visible from both sides at once: the connection receive window stays 32768
   * bytes short and no connection-level WINDOW_UPDATE reaches the wire.
   *
   * A direct connection (no `H2Transport`) is deliberate: it is the only way to
   * reach the machine's reset branch without a body pump whose dequeue credit
   * would mask the true-up.
   */
  private def resetDropCreditCell(): ZIO[Any, Throwable, TestResult] =
    ZIO.attemptBlocking {
      val failure  = new AtomicReference[Throwable](null)
      val finished = new CountDownLatch(1)
      val flow     = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
      val listener = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress)
      val encoder  = new HpackEncoder()

      val runner = Thread
        .ofVirtual()
        .start(() => {
          var serverSocket: java.net.Socket = null
          try {
            serverSocket = listener.accept()
            val connection = new H2Connection(
              serverSocket.getInputStream,
              serverSocket.getOutputStream,
              maxConcurrentStreams = 64,
              flowController = flow,
            )
            // Never dequeue: every charge below stays on the connection's books
            // until the drop path trues it up.
            connection.run(_ => ())
          } catch { case t: Throwable => failure.set(t) }
          finally {
            if (serverSocket != null)
              try serverSocket.close()
              catch { case _: IOException => () }
            try listener.close()
            catch { case _: IOException => () }
            finished.countDown()
          }
        })

      val socket   = new java.net.Socket("127.0.0.1", listener.getLocalPort)
      socket.setSoTimeout(20000)
      val toServer = socket.getOutputStream
      val reader   = new FrameReader(socket.getInputStream)
      try {
        toServer.write(ClientPreface)
        toServer.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
        toServer.flush()
        val first  = reader.read()
        val second = reader.read()
        assertTrue(first.isInstanceOf[Settings], second.isInstanceOf[Settings])

        def bodylessHeaders(streamId: Int): Headers =
          Headers(
            streamId,
            encoder.encode(
              List(
                HeaderField(":method", "GET"),
                HeaderField(":path", "/"),
                HeaderField(":scheme", "http"),
                HeaderField(":authority", "127.0.0.1"),
              ),
            ),
            endStream = true,
            endHeaders = true,
          )

        // Two streams half-closed(remote) by their own HEADERS END_STREAM, then
        // one illegal DATA frame on each: both land on the reset drop path.
        val frameBytes = Array.fill[Byte](16384)(0x41.toByte)
        toServer.write(FrameCodec.encode(bodylessHeaders(1)).toArray)
        toServer.write(FrameCodec.encode(bodylessHeaders(3)).toArray)
        toServer.write(FrameCodec.encode(Data(1, Chunk.fromArray(frameBytes), endStream = false)).toArray)
        toServer.write(FrameCodec.encode(Data(3, Chunk.fromArray(frameBytes), endStream = false)).toArray)
        toServer.flush()

        val expectedWindow          = FlowController.ConnectionReceiveWindow
        var resets                  = List.empty[(Int, H2Error.Code)]
        var connectionWindowUpdates = List.empty[Int]
        // Short reads so a missing WINDOW_UPDATE fails the assertion below
        // promptly instead of blocking on the socket until the test timeout.
        socket.setSoTimeout(2000)
        val deadline                = java.lang.System.currentTimeMillis() + 8000L
        while (
          (resets.length < 2 || connectionWindowUpdates.isEmpty) &&
          java.lang.System.currentTimeMillis() < deadline
        ) {
          try
            reader.read() match {
              case r: RstStream     => resets ::= ((r.streamId, r.errorCode))
              case wu: WindowUpdate => if (wu.streamId == 0) connectionWindowUpdates ::= wu.increment
              case _                => ()
            }
          catch { case _: java.net.SocketTimeoutException => () }
        }
        val failureText             = Option(failure.get()).map(t => t.getClass.getSimpleName + ": " + t.getMessage)
        println(
          s"[H2FlowControlConformanceSpec] reset-drop resets=$resets connectionWus=$connectionWindowUpdates " +
            s"window=${flow.connectionReceiveWindow} expectedWindow=$expectedWindow " +
            s"dequeued=${flow.totalDequeuedBytes} pending=${flow.pendingConnectionCreditBytes} failure=$failureText",
        )
        assertTrue(
          // One RST per offending stream, both for the RFC 9113 5.1 reason.
          resets.sortBy(_._1) == List((1, H2Error.Code.STREAM_CLOSED), (3, H2Error.Code.STREAM_CLOSED)),
          // The dropped bytes were credited back at the connection level ...
          flow.totalDequeuedBytes == 32768L,
          flow.pendingConnectionCreditBytes == 0L,
          // ... and the increment really reached the wire ...
          connectionWindowUpdates == List(32768),
          // ... so the enforced connection receive window is whole again.
          flow.connectionReceiveWindow == expectedWindow,
          failure.get() == null,
        )
      } finally {
        try socket.close()
        catch { case _: IOException => () }
        try listener.close()
        catch { case _: IOException => () }
        runner.join(5000L)
        try toServer.close()
        catch { case _: IOException => () }
      }
    }

  /** Minimal blocking frame reader over a pipe. */
  private final class FrameReader(in: InputStream) {
    private var buf = Chunk.empty[Byte]

    def read(): H2Frame = {
      while (true) {
        FrameCodec.decode(buf) match {
          case Right((frame, rest))           =>
            buf = rest
            return frame
          case Left(H2Error.InsufficientData) =>
            val tmp = new Array[Byte](16384)
            val n   = in.read(tmp)
            if (n < 0) throw new EOFException("closed")
            buf = buf ++ Chunk.fromArray(java.util.Arrays.copyOf(tmp, n))
          case Left(error)                    =>
            throw new AssertionError("frame decode: " + error)
        }
      }
      throw new AssertionError("unreachable")
    }
  }

  // ─── cell 3: slow consumer + sibling upload ───────────────────────────────

  private def slowRoutes(release: CountDownLatch): Routes[Any] =
    Routes(
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
      Route(
        RoutePattern(Method.POST, "/count"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
      Route(
        RoutePattern(Method.GET, "/slow"),
        handler { (_: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromStream(slowBody(release))))
        },
      ),
    )

  /**
   * 1 MiB stream that produces exactly 65535 bytes (the peer's advertised
   * window) and then blocks until released. The transport has therefore spent
   * the whole stream and connection send window and is parked; a sibling stream
   * must still make progress.
   */
  private def slowBody(release: CountDownLatch): Stream[Nothing, Byte] =
    Stream.unfold(0) { index =>
      if (index == 65535) release.await(30L, TimeUnit.SECONDS)
      if (index >= MiB) None
      else Some((((index % 251) & 0xff).toByte, index + 1))
    }

  private final class StreamingClient(val port: Int) extends AutoCloseable {
    private val socket = new Socket("127.0.0.1", port)
    socket.setSoTimeout(30000)
    private val in     = socket.getInputStream
    private val out    = socket.getOutputStream
    private var buf    = Chunk.empty[Byte]

    private val encoder        = new HpackEncoder()
    private val decoder        = new HpackDecoder()
    private val headers        = mutable.Map.empty[Int, List[HeaderField]]
    private val bytes          = mutable.Map.empty[Int, Long].withDefaultValue(0L)
    private val ended          = mutable.Set.empty[Int]
    private val resets         = mutable.ListBuffer.empty[(Int, H2Error.Code)]
    private var goAwayFrame    = Option.empty[(Int, H2Error.Code)]
    private var serverSettings = Map.empty[Int, Long]
    private var connectionSend = H2Settings.DefaultInitialWindowSize.toLong
    private val streamSend     = mutable.Map.empty[Int, Long]

    handshake()

    def resetsList: List[(Int, H2Error.Code)] = resets.toList

    def goAway: Option[(Int, H2Error.Code)] = goAwayFrame

    def responseBytes(streamId: Int): Long = bytes(streamId)

    def responseStatus(streamId: Int): Int =
      headers.get(streamId).flatMap(_.find(_.name == ":status")).map(_.value.toInt).getOrElse(0)

    def sendGet(path: String, streamId: Int): Unit =
      write(requestHeaders("GET", path, streamId, endStream = true))

    def sendWindowUpdate(streamId: Int, increment: Int): Unit =
      write(WindowUpdate(streamId, increment))

    def awaitSlowAtWindow(window: Long, timeoutMs: Long): Unit = {
      val deadline   = java.lang.System.currentTimeMillis() + timeoutMs
      while (bytes(1) < window && java.lang.System.currentTimeMillis() < deadline) pump()
      if (bytes(1) < window)
        throw new AssertionError(s"slow stream only reached ${bytes(1)} of $window bytes")
      // Give the server a moment to hit the park: no further DATA may arrive.
      val quietUntil = java.lang.System.currentTimeMillis() + 300L
      socket.setSoTimeout(50)
      while (java.lang.System.currentTimeMillis() < quietUntil) {
        try pump()
        catch { case _: java.net.SocketTimeoutException => () }
      }
      socket.setSoTimeout(30000)
    }

    def upload(path: String, body: Array[Byte], streamId: Int): Unit = {
      write(requestHeaders("POST", path, streamId, endStream = false))
      streamSend.update(streamId, advertisedInitialWindow)
      var offset   = 0
      while (offset < body.length) {
        val available =
          math
            .min(
              16384L,
              math.min(connectionSend, streamSend.getOrElse(streamId, 0L)),
            )
            .toInt
        if (available <= 0) pump()
        else {
          val end = math.min(offset + available, body.length)
          write(Data(streamId, Chunk.fromArray(java.util.Arrays.copyOfRange(body, offset, end)), end == body.length))
          connectionSend -= (end - offset).toLong
          streamSend.update(streamId, streamSend.getOrElse(streamId, 0L) - (end - offset).toLong)
          offset = end
        }
      }
      val deadline = java.lang.System.currentTimeMillis() + 30000L
      while (!ended.contains(streamId) && java.lang.System.currentTimeMillis() < deadline) pump()
      if (!ended.contains(streamId)) throw new AssertionError("sibling response did not end")
    }

    def awaitEnd(streamId: Int, timeoutMs: Long): Unit = {
      val deadline = java.lang.System.currentTimeMillis() + timeoutMs
      while (!ended.contains(streamId) && java.lang.System.currentTimeMillis() < deadline) pump()
      if (!ended.contains(streamId)) throw new AssertionError(s"stream $streamId did not end")
    }

    override def close(): Unit =
      try socket.close()
      catch { case _: IOException => () }

    private def pump(): Unit =
      readFrame() match {
        case Settings(ack, values) =>
          if (!ack) {
            serverSettings = values.map(s => s.id -> s.value).toMap
            write(Settings(ack = true, Nil))
          }
        case wu: WindowUpdate      =>
          if (wu.streamId == 0) connectionSend += wu.increment.toLong
          else
            streamSend.update(
              wu.streamId,
              streamSend.getOrElse(wu.streamId, advertisedInitialWindow) + wu.increment.toLong,
            )
        case rst: RstStream        =>
          resets += ((rst.streamId, rst.errorCode))
        case g: GoAway             =>
          goAwayFrame = Some((g.lastStreamId, g.errorCode))
        case h: Headers            =>
          decoder.decode(h.headerBlock) match {
            case Right(fields) => headers.update(h.streamId, fields); if (h.endStream) ended += h.streamId
            case Left(error)   => throw new AssertionError("HPACK decode: " + error)
          }
        case d: Data               =>
          bytes.update(d.streamId, bytes(d.streamId) + d.data.length.toLong)
          if (d.endStream) ended += d.streamId
        case _                     => ()
      }

    private def advertisedInitialWindow: Long =
      serverSettings.getOrElse(Setting.INITIAL_WINDOW_SIZE, H2Settings.DefaultInitialWindowSize)

    private def requestHeaders(method: String, path: String, streamId: Int, endStream: Boolean): Headers =
      Headers(
        streamId,
        encoder.encode(
          List(
            HeaderField(":method", method),
            HeaderField(":path", path),
            HeaderField(":scheme", "http"),
            HeaderField(":authority", s"127.0.0.1:$port"),
          ),
        ),
        endStream = endStream,
        endHeaders = true,
      )

    private def write(frame: H2Frame): Unit = {
      out.write(FrameCodec.encode(frame).toArray)
      out.flush()
    }

    private def readFrame(): H2Frame = {
      while (true) {
        FrameCodec.decode(buf) match {
          case Right((frame, rest))           =>
            buf = rest
            return frame
          case Left(H2Error.InsufficientData) =>
            val tmp = new Array[Byte](16384)
            val n   = in.read(tmp)
            if (n < 0) throw new EOFException("closed")
            buf = buf ++ Chunk.fromArray(java.util.Arrays.copyOf(tmp, n))
          case Left(error)                    =>
            throw new AssertionError("frame decode: " + error)
        }
      }
      throw new AssertionError("unreachable")
    }

    private def handshake(): Unit = {
      out.write(ClientPreface)
      out.write(FrameCodec.encode(Settings(ack = false, Nil)).toArray)
      out.flush()
      var done = false
      while (!done) {
        readFrame() match {
          case Settings(false, values) =>
            serverSettings = values.map(s => s.id -> s.value).toMap
            write(Settings(ack = true, Nil))
          case Settings(true, _)       => done = true
          case _                       => ()
        }
      }
    }
  }

  private def withServer[R](routes: Routes[Any])(
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          ServerHandle.live(
            List(
              new H2Transport(routes, Context.empty, Connector(bind = BindAddress.localhost(0)), DefectHandler.default)
                .start(),
            ),
          ),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, p) => p
          case other                  => throw new AssertionError("Expected TCP binding but found: " + other)
        }
        use(port)
      }
}
