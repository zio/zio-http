package zio.http

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters._

import zio._
import zio.blocks.chunk.Chunk
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h2.FrameCodec
import zio.http.h2.H2Error
import zio.http.h2.H2Frame
import zio.http.h2.H2Frame._
import zio.http.h2.Setting
import zio.http.h2.hpack.HeaderField
import zio.http.h2.hpack.Hpack

/**
 * Bounded-memory, protocol-safety, and flow-control hardening for the streaming
 * HTTP/2 upload demultiplexer on both the one-shot (H2WireClient) and pooled
 * (PooledH2Connection) legs.
 *
 * All scenarios use a deterministic raw stub server: zero initial stream send
 * window so the client must demultiplex while uploading, and scripted response
 * frames (floods, inactive-stream frames, PUSH_PROMISE, padded DATA) so
 * failures happen from the client's invariants, never from sleeps or timing.
 */
object H2ClientHardeningSpec extends ZIOSpecDefault {

  private val EmptyFloodFrames          = 2000
  private val PaddedFloodFrames         = 2000
  private val MaxResponseForPaddedFlood = 4096L
  private val CoalescedUploadBytes      = 200000
  private val CoalescedPing             = Chunk.fromArray(Array[Byte](1, 2, 3, 4, 5, 6, 7, 8))

  def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2ClientHardeningSpec")(
      test("one-shot zero-window empty-DATA flood fails at the queued frame bound without timeout") {
        withStubServer(handleFlood(FloodMode.EmptyActive)) { (port, _) =>
          val driver    = LoomH2ClientDriver(ClientConfig(alpn = ClientAlpnPolicy.StrictH2))
          val started   = java.lang.System.nanoTime()
          val error     =
            try {
              driver.send(Request.post(absUrl(s"http://127.0.0.1:$port/flood"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            }
          val elapsedMs = (java.lang.System.nanoTime() - started) / 1000000L
          proof(s"oneshot-empty-flood error=${describe(error)} elapsedMs=$elapsedMs")
          assertTrue(
            error.isInstanceOf[IOException],
            Option(error.getMessage).exists(_.contains("queued frame bound")),
            elapsedMs < 5000L,
          )
        }
      },
      test("pooled zero-window empty-DATA flood fails at the queued frame bound and releases the slot") {
        withStubServer(handleFlood(FloodMode.EmptyActive)) { (port, _) =>
          val pool      = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          val started   = java.lang.System.nanoTime()
          val error     =
            try {
              pool.send(Request.post(absUrl(s"http://127.0.0.1:$port/flood"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            } finally {
              // keep the pool alive through the assertion; closed below
            }
          val elapsedMs = (java.lang.System.nanoTime() - started) / 1000000L
          val stats     = pool.stats
          pool.close()
          proof(s"pooled-empty-flood error=${describe(error)} elapsedMs=$elapsedMs stats=$stats")
          assertTrue(
            error.isInstanceOf[IOException],
            Option(error.getMessage).exists(_.contains("queued frame bound")),
            elapsedMs < 5000L,
            stats.checkedOut == 0,
            stats.queued == 0,
          )
        }
      },
      test("inactive-stream frames during upload are protocol errors on both H2 legs") {
        val expected = "inactive stream"
        withStubServer(handleFlood(FloodMode.OtherStream)) { (port, _) =>
          val driverError =
            try {
              LoomH2ClientDriver(ClientConfig(alpn = ClientAlpnPolicy.StrictH2))
                .send(Request.post(absUrl(s"http://127.0.0.1:$port/inactive"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            }
          val pool        = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          val pooledError =
            try {
              pool.send(Request.post(absUrl(s"http://127.0.0.1:$port/inactive"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            }
          val stats       = pool.stats
          pool.close()
          proof(
            s"inactive-stream driver=${describe(driverError)} pooled=${describe(pooledError)} stats=$stats",
          )
          assertTrue(
            driverError.isInstanceOf[IOException],
            Option(driverError.getMessage).exists(_.contains(expected)),
            pooledError.isInstanceOf[IOException],
            Option(pooledError.getMessage).exists(_.contains(expected)),
            stats.checkedOut == 0,
          )
        }
      },
      test("server PUSH_PROMISE is rejected and clients advertise ENABLE_PUSH=0") {
        withStubServer(handleFlood(FloodMode.PushPromise)) { (port, state) =>
          val driverError  =
            try {
              LoomH2ClientDriver(ClientConfig(alpn = ClientAlpnPolicy.StrictH2))
                .send(Request.post(absUrl(s"http://127.0.0.1:$port/push"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            }
          val pool         = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          val pooledError  =
            try {
              pool.send(Request.post(absUrl(s"http://127.0.0.1:$port/push"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            }
          pool.close()
          val settingsSeen = state.clientSettingsHistory.asScala.toList
          val advertised   =
            settingsSeen.nonEmpty &&
              settingsSeen.forall(_.exists(s => s.id == Setting.ENABLE_PUSH && s.value == 0L))
          proof(s"push driver=${describe(driverError)} pooled=${describe(pooledError)} pushZero=$advertised")
          assertTrue(
            advertised,
            driverError.isInstanceOf[IOException],
            Option(driverError.getMessage).exists(_.contains("push")),
            pooledError.isInstanceOf[IOException],
            Option(pooledError.getMessage).exists(_.contains("push")),
          )
        }
      },
      test("padded active-stream flood is bounded by wire-byte accounting on both H2 legs") {
        withStubServer(handleFlood(FloodMode.PaddedActive)) { (port, _) =>
          val config      = ClientConfig(
            maxResponseBodySize = MaxResponseForPaddedFlood,
            alpn = ClientAlpnPolicy.StrictH2,
          )
          val driverError =
            try {
              LoomH2ClientDriver(config)
                .send(Request.post(absUrl(s"http://127.0.0.1:$port/padded-flood"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            }
          val pool        = PooledLoomH2Client(
            config.copy(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)),
          )
          val pooledError =
            try {
              pool.send(Request.post(absUrl(s"http://127.0.0.1:$port/padded-flood"), Body.fromString("payload")))
              null
            } catch {
              case failure: Throwable => failure
            }
          pool.close()
          proof(
            s"padded-flood driver=${describe(driverError)} pooled=${describe(pooledError)}",
          )
          assertTrue(
            driverError.isInstanceOf[IOException],
            Option(driverError.getMessage).exists(_.contains("queued byte bound")),
            pooledError.isInstanceOf[IOException],
            Option(pooledError.getMessage).exists(_.contains("queued byte bound")),
          )
        }
      },
      test("padded DATA frames exceeding the initial flow-control window complete on both H2 legs") {
        withStubServer(handlePaddedResponse) { (port, _) =>
          val config   = ClientConfig(
            requestTimeout = Duration.ofSeconds(2),
            alpn = ClientAlpnPolicy.StrictH2,
          )
          val driver   = LoomH2ClientDriver(config)
          val oneShot  = driver.send(Request.get(absUrl(s"http://127.0.0.1:$port/padded")))
          val oneBody  = oneShot.body.toArray
          val pool     = PooledLoomH2Client(
            config.copy(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)),
          )
          val pooled   =
            try {
              val response = pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/padded")))
              response.body.toArray
            } finally pool.close()
          val expected = 300 * 1000
          proof(s"padded-window oneshot=${oneBody.length} pooled=${pooled.length} expected=$expected")
          assertTrue(
            oneShot.status == Status.Ok,
            oneBody.length == expected,
            oneBody.headOption.contains(0x5a.toByte),
            oneBody.lastOption.contains(0x5a.toByte),
            pooled.length == expected,
            pooled.headOption.contains(0x5a.toByte),
            pooled.lastOption.contains(0x5a.toByte),
          )
        }
      },
      test("request body stream failure before first DATA propagates original error with one request attempt") {
        val boom = new IllegalStateException("body-boom-before-first-chunk")
        withStubServer(handleRecordRequests) { (port, state) =>
          val pool                                                    = PooledLoomH2Client(
            ClientConfig(
              requestTimeout = Duration.ofSeconds(3),
              pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
            ),
          )
          val failingStream: zio.blocks.streams.Stream[Nothing, Byte] =
            zio.blocks.streams.Stream.unfold(0) { _ => throw boom }
          val failingBody                                             = Body.fromStream(failingStream)
          val error                                                   =
            try {
              pool.send(Request.post(absUrl(s"http://127.0.0.1:$port/boom"), failingBody))
              null
            } catch {
              case failure: Throwable => failure
            } finally {
              // keep pool open for stats below
            }
          val stats                                                   = pool.stats
          pool.close()
          proof(
            s"body-error error=${describe(error)} same=${error eq boom} " +
              s"accepted=${state.accepted.get()} requests=${state.requests.get()} dataFrames=${state.dataFrames.get()} stats=$stats",
          )
          assertTrue(
            error eq boom,
            state.accepted.get() == 1,
            state.requests.get() == 1,
            state.dataFrames.get() == 0,
            stats.checkedOut == 0,
          )
        }
      },
      test("coalesced handshake frames survive into the first pooled request") {
        withStubServer(handleCoalescedHandshake) { (port, state) =>
          val pool    = PooledLoomH2Client(
            ClientConfig(
              requestTimeout = Duration.ofSeconds(3),
              pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
            ),
          )
          val payload = Array.fill[Byte](CoalescedUploadBytes)(0x75.toByte)
          val error   =
            try {
              val response =
                pool.send(Request.post(absUrl(s"http://127.0.0.1:$port/coalesced"), Body.fromArray(payload)))
              val body     = new String(response.body.toArray, StandardCharsets.UTF_8)
              if (response.status != Status.Ok || body != "coalesced-ok")
                throw new AssertionError(s"bad response: status=${response.status} body=$body")
              null
            } catch {
              case failure: Throwable => failure
            }
          val stats   = pool.stats
          pool.close()
          proof(
            s"coalesced-handshake error=${describe(error)} upload=${state.uploadBytes.get()} " +
              s"endStream=${state.uploadEndStream.get()} settingsAcked=${state.settingsAcked.get()} " +
              s"pingsAcked=${state.pingsAcked.get()} stats=$stats",
          )
          assertTrue(
            error == null,
            state.uploadBytes.get() == CoalescedUploadBytes.toLong,
            state.uploadEndStream.get(),
            state.settingsAcked.get() == 2,
            state.pingsAcked.get() == 1,
            stats.checkedOut == 0,
          )
        }
      },
    ) @@ sequential

  // ---------------------------------------------------------------------------
  // Stub server modes
  // ---------------------------------------------------------------------------

  private sealed trait FloodMode
  private object FloodMode {
    case object EmptyActive  extends FloodMode
    case object OtherStream  extends FloodMode
    case object PushPromise  extends FloodMode
    case object PaddedActive extends FloodMode
  }

  private final class StubState {
    val accepted              = new AtomicInteger(0)
    val requests              = new AtomicInteger(0)
    val dataFrames            = new AtomicInteger(0)
    val settingsAcked         = new AtomicInteger(0)
    val pingsAcked            = new AtomicInteger(0)
    val uploadBytes           = new AtomicLong(0L)
    val uploadEndStream       = new AtomicBoolean(false)
    val clientSettingsHistory = new java.util.concurrent.ConcurrentLinkedQueue[List[Setting]]()
  }

  private def handleFlood(mode: FloodMode)(socket: Socket, state: StubState): Unit = {
    val (input, output, reader) = handshake(socket, state, List(Setting(Setting.INITIAL_WINDOW_SIZE, 0L)))
    val streamId                = awaitRequestHeaders(reader, state)
    try {
      mode match {
        case FloodMode.EmptyActive  => floodActive(output, streamId, EmptyFloodFrames, padded = false)
        case FloodMode.PaddedActive => floodActive(output, streamId, PaddedFloodFrames, padded = true)
        case FloodMode.OtherStream  =>
          var index = 0
          while (index < 100) {
            writeFrame(output, Data(streamId + 2, Chunk.fromArray(Array[Byte](1)), endStream = false))
            index += 1
          }
          output.flush()
        case FloodMode.PushPromise  =>
          writeFrame(output, PushPromise(streamId, 2, Chunk.empty, endHeaders = true))
          output.flush()
      }
      // Unblock an unpatched client: after the finite scripted flood/reset
      // sequence a reset surfaces as an error instead of hanging forever.
      if (mode != FloodMode.PaddedActive) {
        writeFrame(output, RstStream(streamId, H2Error.Code.CANCEL))
        output.flush()
      } else {
        writeFrame(output, RstStream(streamId, H2Error.Code.CANCEL))
        output.flush()
      }
      try input.read()
      catch { case _: Throwable => () }
    } catch {
      case _: Throwable => ()
    }
  }

  private def floodActive(output: OutputStream, streamId: Int, count: Int, padded: Boolean): Unit = {
    var index = 0
    while (index < count) {
      val frame =
        if (padded) Data(streamId, Chunk.empty, endStream = false, padLength = 255)
        else Data(streamId, Chunk.empty, endStream = false)
      writeFrame(output, frame)
      if ((index & 15) == 15) output.flush()
      index += 1
    }
    output.flush()
  }

  private def handleRecordRequests(socket: Socket, state: StubState): Unit = {
    val (_, output, reader) = handshake(socket, state, Nil)
    val _                   = awaitRequestHeaders(reader, state)
    // Drain frames briefly: a correct client fails pulling the body before
    // sending any DATA; record anything that still arrives for the assertion.
    try {
      socket.setSoTimeout(2000)
      var open = true
      while (open) {
        reader.readFrame() match {
          case Data(_, _, _, _) =>
            state.dataFrames.incrementAndGet()
          case RstStream(_, _)  =>
            open = false
          case _                => ()
        }
      }
    } catch {
      case _: Throwable => ()
    }
    try {
      writeFrame(output, RstStream(1, H2Error.Code.CANCEL))
      output.flush()
    } catch { case _: Throwable => () }
  }

  private def handleCoalescedHandshake(socket: Socket, state: StubState): Unit = {
    val (_, output, reader) = readClientHandshake(socket, state)
    val coalesced           = new java.io.ByteArrayOutputStream()
    writeFrame(coalesced, Settings(ack = false, List(Setting(Setting.INITIAL_WINDOW_SIZE, 1L << 20))))
    writeFrame(coalesced, Settings(ack = false, List(Setting(Setting.MAX_FRAME_SIZE, 16384L))))
    writeFrame(coalesced, WindowUpdate(0, 1 << 20))
    writeFrame(coalesced, Ping(ack = false, CoalescedPing))
    writeFrame(coalesced, Settings(ack = true, Nil))
    output.write(coalesced.toByteArray)
    output.flush()

    var streamId        = 0
    var requestFinished = false
    while (!requestFinished) {
      reader.readFrame() match {
        case Settings(true, _)                              =>
          state.settingsAcked.incrementAndGet()
        case Ping(true, data) if data == CoalescedPing      =>
          state.pingsAcked.incrementAndGet()
        case Headers(id, _, endStream, _, _, _)             =>
          streamId = id
          if (endStream) state.uploadEndStream.set(true)
        case Data(id, data, endStream, _) if id == streamId =>
          state.uploadBytes.addAndGet(data.length.toLong)
          if (endStream) state.uploadEndStream.set(true)
        case RstStream(_, _)                                =>
          requestFinished = true
        case _                                              => ()
      }
      if (!requestFinished)
        requestFinished = state.uploadEndStream.get() &&
          state.settingsAcked.get() >= 2 &&
          state.pingsAcked.get() >= 1
    }
    val responseBlock   = Hpack.encode(List(HeaderField(":status", "200")))
    writeFrame(output, Headers(streamId, responseBlock, endStream = false, endHeaders = true))
    writeFrame(
      output,
      Data(streamId, Chunk.fromArray("coalesced-ok".getBytes(StandardCharsets.UTF_8)), endStream = true),
    )
    output.flush()
  }

  private def handlePaddedResponse(socket: Socket, state: StubState): Unit = {
    val (_, output, reader) = handshake(socket, state, Nil)
    val streamId            = awaitRequestHeaders(reader, state)
    val responseBlock       = Hpack.encode(List(HeaderField(":status", "200")))
    writeFrame(output, Headers(streamId, responseBlock, endStream = false, endHeaders = true))
    output.flush()

    val payloadBytes = 1000
    val padLength    = 255
    val wireBytes    = payloadBytes.toLong + 1L + padLength.toLong
    val payload      = Chunk.fromArray(Array.fill(payloadBytes)(0x5a.toByte))
    val totalFrames  = 300
    var connWindow   = 65535L
    var streamWindow = 65535L
    var index        = 0
    while (index < totalFrames) {
      while (connWindow < wireBytes || streamWindow < wireBytes) {
        reader.readFrame() match {
          case WindowUpdate(0, increment)          =>
            connWindow += increment
          case WindowUpdate(`streamId`, increment) =>
            streamWindow += increment
          case Ping(false, data)                   =>
            writeFrame(output, Ping(ack = true, data))
            output.flush()
          case Settings(false, _)                  =>
            writeFrame(output, Settings(ack = true, Nil))
            output.flush()
          case _                                   => ()
        }
      }
      val last = index == totalFrames - 1
      writeFrame(output, Data(streamId, payload, endStream = last, padLength = padLength))
      output.flush()
      connWindow -= wireBytes
      streamWindow -= wireBytes
      index += 1
    }
    // Let the client consume the final frame and flush its credit updates (or
    // close after the response) before this stub closes the socket.
    try {
      socket.setSoTimeout(3000)
      var reading = true
      while (reading) {
        reader.readFrame() match {
          case RstStream(_, _) => reading = false
          case _               => ()
        }
      }
    } catch {
      case _: Throwable => ()
    }
  }

  // ---------------------------------------------------------------------------
  // Stub framing helpers
  // ---------------------------------------------------------------------------

  private def withStubServer(handler: (Socket, StubState) => Unit)(
    use: (Int, StubState) => TestResult,
  ): TestResult = {
    val state        = new StubState
    val serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val running      = new AtomicBoolean(true)
    val acceptor     = Thread.ofVirtual().name("h2-hardening-stub").start { () =>
      while (running.get()) {
        try {
          val socket = serverSocket.accept()
          state.accepted.incrementAndGet()
          Thread
            .ofVirtual()
            .name("h2-hardening-stub-conn")
            .start(() => {
              try handler(socket, state)
              catch { case _: Throwable => () }
              finally {
                try socket.close()
                catch { case _: Throwable => () }
              }
            })
        } catch {
          case _: java.net.SocketException => ()
        }
      }
    }
    try use(serverSocket.getLocalPort, state)
    finally {
      running.set(false)
      try serverSocket.close()
      catch { case _: Throwable => () }
      acceptor.join(5000L)
    }
  }

  private def readClientHandshake(
    socket: Socket,
    state: StubState,
  ): (InputStream, OutputStream, StubFrameReader) = {
    socket.setSoTimeout(15000)
    val input  = socket.getInputStream
    val output = socket.getOutputStream
    readPreface(input)
    val reader = new StubFrameReader(input)
    var done   = false
    while (!done) {
      reader.readFrame() match {
        case Settings(false, clientSettings) =>
          state.clientSettingsHistory.add(clientSettings)
          done = true
        case _                               => ()
      }
    }
    (input, output, reader)
  }

  private def handshake(
    socket: Socket,
    state: StubState,
    settings: List[Setting],
  ): (InputStream, OutputStream, StubFrameReader) = {
    val (input, output, reader) = readClientHandshake(socket, state)
    writeFrame(output, Settings(ack = false, settings))
    writeFrame(output, Settings(ack = true, Nil))
    output.flush()
    (input, output, reader)
  }

  private def awaitRequestHeaders(reader: StubFrameReader, state: StubState): Int = {
    var streamId = 1
    var done     = false
    while (!done) {
      reader.readFrame() match {
        case Headers(id, _, _, endHeaders, _, _) =>
          state.requests.incrementAndGet()
          streamId = id
          if (endHeaders) done = true
          else {
            var headerDone = false
            while (!headerDone) {
              reader.readFrame() match {
                case Continuation(`id`, _, tailEnd) => if (tailEnd) headerDone = true
                case _                              => ()
              }
            }
            done = true
          }
        case Ping(false, data)                   =>
          // no output available here; ignore (server sends its own pings in flood tests)
          val _ = data
        case _                                   => ()
      }
    }
    streamId
  }

  private def readPreface(input: InputStream): Unit = {
    val want = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
    val seen = new Array[Byte](want.length)
    var off  = 0
    while (off < seen.length) {
      val read = input.read(seen, off, seen.length - off)
      if (read < 0) throw new EOFException("stub: EOF in preface")
      off += read
    }
    if (!java.util.Arrays.equals(seen, want)) throw new IOException("stub: bad preface")
  }

  private def writeFrame(output: OutputStream, frame: H2Frame): Unit = {
    val bytes = FrameCodec.encode(frame).toArray
    output.write(bytes, 0, bytes.length)
  }

  private def absUrl(raw: String): URL =
    URL.parse(raw).fold(err => throw new IllegalArgumentException("Invalid test URL: " + err), identity)

  private def describe(error: Throwable): String =
    if (error == null) "null" else error.getClass.getSimpleName + ":" + Option(error.getMessage).getOrElse("")

  private def proof(line: String): Unit =
    println(s">> [H2ClientHardeningSpec] $line")

  private final class StubFrameReader(input: InputStream) {
    private var buffer = Chunk.empty[Byte]

    def readFrame(): H2Frame = {
      var result: H2Frame = null
      while (result == null) {
        FrameCodec.decode(buffer) match {
          case Right((decoded, rest))         =>
            buffer = rest
            result = decoded
          case Left(H2Error.InsufficientData) =>
            val chunk = new Array[Byte](8192)
            val read  = input.read(chunk)
            if (read < 0) throw new EOFException("stub: EOF mid-frame")
            buffer = buffer ++ Chunk.fromArray(java.util.Arrays.copyOf(chunk, read))
          case Left(error)                    =>
            throw new IOException("stub: bad frame: " + error)
        }
      }
      result
    }
  }
}
