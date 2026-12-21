package zio.http

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.streams.Stream
import zio.test.TestAspect.sequential
import zio.test._
import zio.http.ResultType._
import zio.http.h2.FrameCodec
import zio.http.h2.H2Error
import zio.http.h2.H2Frame
import zio.http.h2.H2Frame._
import zio.http.h2.Setting
import zio.http.h2.hpack.HeaderField
import zio.http.h2.hpack.HpackCodec

/**
 * Streaming request uploads across every client leg.
 *
 * Covers incremental chunked uploads against real [[LoomServer]] routes
 * (pooled, one-shot, and JDK legs), unknown-length framing (no content-length,
 * terminal END_STREAM), early responses arriving mid-upload (response HEADERS
 * and early RST_STREAM are never dropped), cancellation and deadlines during
 * upload, and pooled slot/connection reuse after streamed uploads.
 */
object StreamingUploadSpec extends ZIOSpecDefault {

  private val BigBytes   = 1024 * 1024
  private val SmallBytes = 40 * 1024
  private val ChunkSize  = 16 * 1024

  def spec: Spec[TestEnvironment & Scope, Any] =
    suite("StreamingUploadSpec")(
      test("PooledLoomH2Client streams a large chunked upload to a real LoomServer") {
        withLoomServer(uploadRoutes()) { port =>
          val pulled = new AtomicInteger(0)
          val pool   = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val body     = Body.fromStream(chunkedBytes(BigBytes, ChunkSize, pulled))
            val response = pool.send(Request.post(absUrl(s"http://127.0.0.1:$port/upload"), body))
            val text     = new String(response.body.toArray, StandardCharsets.UTF_8)
            assertTrue(
              response.status == Status.Ok,
              text == expectedUploadSummary(BigBytes),
              pulled.get() > 1,
              pulled.get() == (BigBytes + ChunkSize - 1) / ChunkSize,
            )
          } finally pool.close()
        }
      },
      test("LoomH2ClientDriver streams a large chunked upload to a real LoomServer") {
        withLoomServer(uploadRoutes()) { port =>
          val pulled   = new AtomicInteger(0)
          val driver   = LoomH2ClientDriver(ClientConfig())
          val body     = Body.fromStream(chunkedBytes(BigBytes, ChunkSize, pulled))
          val response = driver.send(Request.post(absUrl(s"http://127.0.0.1:$port/upload"), body))
          val text     = new String(response.body.toArray, StandardCharsets.UTF_8)
          assertTrue(
            response.status == Status.Ok,
            text == expectedUploadSummary(BigBytes),
            pulled.get() > 1,
          )
        }
      },
      test("JavaH2Client streams a large chunked upload to a real LoomServer") {
        withLoomServer(uploadRoutes(), Protocol.H1C()) { port =>
          val pulled   = new AtomicInteger(0)
          val client   = JavaH2Client(ClientConfig())
          val body     = Body.fromStream(chunkedBytes(BigBytes, ChunkSize, pulled))
          val response = client.send(Request.post(absUrl(s"http://127.0.0.1:$port/upload"), body))
          val text     = new String(response.body.toArray, StandardCharsets.UTF_8)
          assertTrue(
            response.status == Status.Ok,
            text == expectedUploadSummary(BigBytes),
            pulled.get() > 1,
          )
        }
      },
      test("unknown-length request bodies upload with END_STREAM and no content-length on both H2 legs") {
        withStubServer() { stub =>
          val chunks  = 5
          val payload = chunks * 8192
          val driver  = LoomH2ClientDriver(ClientConfig())
          val pooled  = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val bodyA = Body.fromStream(chunkedBytes(payload, 8192))
            val respA = driver.send(Request.post(absUrl(s"http://127.0.0.1:${stub.port}/capture"), bodyA))
            val textA = new String(respA.body.toArray, StandardCharsets.UTF_8)
            val capA  = stub.captured.get()

            val bodyB = Body.fromStream(chunkedBytes(payload, 8192))
            val respB = pooled.send(Request.post(absUrl(s"http://127.0.0.1:${stub.port}/capture"), bodyB))
            val textB = new String(respB.body.toArray, StandardCharsets.UTF_8)
            val capB  = stub.captured.get()

            assertTrue(
              respA.status == Status.Ok,
              textA == "captured",
              respB.status == Status.Ok,
              textB == "captured",
              capA.contentLength.isEmpty,
              capB.contentLength.isEmpty,
              capA.bodyLength == payload.toLong,
              capB.bodyLength == payload.toLong,
              capA.bodySum == expectedSum(payload),
              capB.bodySum == expectedSum(payload),
              capA.dataFrames > 1,
              capB.dataFrames > 1,
              capA.lastDataEndStream,
              capB.lastDataEndStream,
            )
          } finally pooled.close()
        }
      },
      test("known-length streaming request carries content-length and END_STREAM on the final DATA frame") {
        withStubServer() { stub =>
          val bytes    = Array.tabulate(SmallBytes)(i => payloadByte(i))
          val body     = Body.fromStream(Stream.fromIterable(bytes.toVector))
          val driver   = LoomH2ClientDriver(ClientConfig())
          val response = driver.send(Request.post(absUrl(s"http://127.0.0.1:${stub.port}/capture"), body))
          val text     = new String(response.body.toArray, StandardCharsets.UTF_8)
          val cap      = stub.captured.get()
          assertTrue(
            response.status == Status.Ok,
            text == "captured",
            cap.contentLength.contains(SmallBytes.toString),
            cap.bodyLength == SmallBytes.toLong,
            cap.bodySum == expectedSum(SmallBytes),
            cap.lastDataEndStream,
            cap.dataFrames == (SmallBytes + ChunkSize - 1) / ChunkSize,
          )
        }
      },
      test("early 413 response mid-upload is delivered and the pooled connection remains reusable") {
        withStubServer() { stub =>
          val pulled = new AtomicInteger(0)
          val pool   = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val body     = Body.fromStream(chunkedBytes(BigBytes, ChunkSize, pulled))
            val resp     = pool.send(Request.post(absUrl(s"http://127.0.0.1:${stub.port}/early-413"), body))
            val text     = new String(resp.body.toArray, StandardCharsets.UTF_8)
            val next     = pool.send(Request.get(absUrl(s"http://127.0.0.1:${stub.port}/ok")))
            val nextText = new String(next.body.toArray, StandardCharsets.UTF_8)
            assertTrue(
              resp.status == Status.PayloadTooLarge,
              text == "early-413-body",
              pulled.get() < (BigBytes + ChunkSize - 1) / ChunkSize,
              next.status == Status.Ok,
              nextText == "pool-ok",
              stub.accepted.get() == 1,
              pool.stats.checkedOut == 0,
            )
          } finally pool.close()
        }
      },
      test("early 200 response mid-upload reaches the one-shot response path without dropping HEADERS") {
        withStubServer() { stub =>
          val pulled   = new AtomicInteger(0)
          val driver   = LoomH2ClientDriver(ClientConfig())
          val body     = Body.fromStream(chunkedBytes(BigBytes, ChunkSize, pulled))
          val response = driver.send(Request.post(absUrl(s"http://127.0.0.1:${stub.port}/early-200"), body))
          val text     = new String(response.body.toArray, StandardCharsets.UTF_8)
          assertTrue(
            response.status == Status.Ok,
            text == "early-200-body",
            pulled.get() < (BigBytes + ChunkSize - 1) / ChunkSize,
          )
        }
      },
      test("early LoomServer response-first reset is surfaced as the complete response and preserves pooling") {
        withLoomServer(earlyRoutes()) { port =>
          val pool = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val pulled = new AtomicInteger(0)
            val resp   = pool.send(
              Request.post(
                absUrl(s"http://127.0.0.1:$port/early"),
                Body.fromStream(chunkedBytes(BigBytes, ChunkSize, pulled)),
              ),
            )
            val text   = new String(resp.body.toArray, StandardCharsets.UTF_8)
            val next   = pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/ok")))
            val nextTx = new String(next.body.toArray, StandardCharsets.UTF_8)
            assertTrue(
              resp.status == Status.PayloadTooLarge,
              text == "server-early",
              next.status == Status.Ok,
              nextTx == "after-early",
              pool.stats.checkedOut == 0,
            )
          } finally pool.close()
        }
      },
      test("HEADERS-only failure before first DATA is retried without consuming the body stream") {
        withStubServer(connectionNumber =>
          if (connectionNumber == 1) List(Setting(Setting.INITIAL_WINDOW_SIZE, 0L)) else Nil,
        ) { stub =>
          val payload = 5 * 8192
          val pulled  = new AtomicInteger(0)
          val pool    = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val body     = Body.fromStream(chunkedBytes(payload, 8192, pulled))
            val response = pool.send(Request.post(absUrl(s"http://127.0.0.1:${stub.port}/retry-header"), body))
            val text     = new String(response.body.toArray, StandardCharsets.UTF_8)
            val cap      = stub.captured.get()
            assertTrue(
              response.status == Status.Ok,
              text == "retried-ok",
              cap != null,
              cap.bodyLength == payload.toLong,
              cap.bodySum == expectedSum(payload),
              cap.contentLength.isEmpty,
              cap.lastDataEndStream,
              stub.accepted.get() == 2,
              pool.stats.checkedOut == 0,
            )
          } finally pool.close()
        }
      },
      test("early RST_STREAM mid-upload aborts the upload and surfaces the reset on both H2 legs") {
        withStubServer() { stub =>
          val driver      = LoomH2ClientDriver(ClientConfig(alpn = ClientAlpnPolicy.StrictH2))
          val driverError =
            try {
              driver.send(
                Request.post(
                  absUrl(s"http://127.0.0.1:${stub.port}/early-rst"),
                  Body.fromStream(chunkedBytes(BigBytes, ChunkSize)),
                ),
              )
              None
            } catch {
              case failure: Throwable => Some(failure)
            }
          val pool        = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val pooledError =
              try {
                pool.send(
                  Request.post(
                    absUrl(s"http://127.0.0.1:${stub.port}/early-rst"),
                    Body.fromStream(chunkedBytes(BigBytes, ChunkSize)),
                  ),
                )
                None
              } catch {
                case failure: Throwable => Some(failure)
              }
            assertTrue(
              driverError.exists(isResetFailure),
              pooledError.exists(isResetFailure),
              pool.stats.checkedOut == 0,
            )
          } finally pool.close()
        }
      },
      test("cancellation mid-upload releases the pooled slot with CancellationException") {
        withStubServer() { stub =>
          val pool = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val exchange  = pool.sendCancellable(
              Request.post(
                absUrl(s"http://127.0.0.1:${stub.port}/hold"),
                Body.fromStream(chunkedBytes(BigBytes, ChunkSize)),
              ),
            )
            val outcome   = new AtomicReference[Either[Throwable, Response]]()
            val waiter    = Thread
              .ofVirtual()
              .name("streaming-cancel-await")
              .start(() => {
                try outcome.set(Right(exchange.await()))
                catch { case failure: Throwable => outcome.set(Left(failure)) }
              })
            waitUntil("upload data reaches stub", 5000L)(stub.uploadDataSeen.get() > 0L)
            exchange.cancel()
            waiter.join(8000L)
            val cancelled = outcome.get() match {
              case Left(_: java.util.concurrent.CancellationException) => true
              case _                                                   => false
            }
            assertTrue(
              !waiter.isAlive,
              cancelled,
              pool.stats.checkedOut == 0,
            )
          } finally pool.close()
        }
      },
      test("upload deadline while blocked on send window surfaces TimeoutException") {
        withStubServer() { stub =>
          val pool = PooledLoomH2Client(
            ClientConfig(
              deadline = DeadlineConfig(requestTimeout = Some(java.time.Duration.ofMillis(500))),
              pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
            ),
          )
          try {
            val start   = java.lang.System.currentTimeMillis()
            val error   =
              try {
                pool.send(
                  Request.post(
                    absUrl(s"http://127.0.0.1:${stub.port}/hold"),
                    Body.fromStream(chunkedBytes(BigBytes, ChunkSize)),
                  ),
                )
                None
              } catch {
                case failure: Throwable => Some(failure)
              }
            val elapsed = java.lang.System.currentTimeMillis() - start
            assertTrue(
              error.exists(_.isInstanceOf[TimeoutException]),
              elapsed < 5000L,
              pool.stats.checkedOut == 0,
            )
          } finally pool.close()
        }
      },
      test("pooled slot and connection are reused after streamed uploads") {
        withStubServer() { stub =>
          val pool = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
          try {
            val first      = pool.send(
              Request.post(
                absUrl(s"http://127.0.0.1:${stub.port}/echo"),
                Body.fromStream(chunkedBytes(200 * 1024, ChunkSize)),
              ),
            )
            val firstText  = new String(first.body.toArray, StandardCharsets.UTF_8)
            val second     = pool.send(
              Request.post(
                absUrl(s"http://127.0.0.1:${stub.port}/echo"),
                Body.fromStream(chunkedBytes(200 * 1024, ChunkSize)),
              ),
            )
            val secondText = new String(second.body.toArray, StandardCharsets.UTF_8)
            assertTrue(
              firstText == (200 * 1024).toString,
              secondText == (200 * 1024).toString,
              stub.accepted.get() == 1,
              pool.stats.checkedOut == 0,
            )
          } finally pool.close()
        }
      },
    ) @@ sequential

  private def payloadByte(index: Int): Byte = ((index * 31 + 7) & 0xff).toByte

  private def expectedSum(total: Int): Long = {
    var sum = 0L
    var i   = 0
    while (i < total) {
      sum += (payloadByte(i) & 0xff).toLong
      i += 1
    }
    sum
  }

  private def expectedUploadSummary(total: Int): String =
    s"uploaded:$total:${expectedSum(total)}:-"

  private def chunkedBytes(
    total: Int,
    chunkSize: Int,
    pulled: AtomicInteger = new AtomicInteger(0),
  ): Stream[Nothing, Byte] = {
    val chunkCount = (total + chunkSize - 1) / chunkSize
    Stream
      .unfold(0) { chunkIndex =>
        if (chunkIndex >= chunkCount) None
        else {
          val start = chunkIndex * chunkSize
          val len   = math.min(chunkSize, total - start)
          val bytes = new Array[Byte](len)
          var i     = 0
          while (i < len) {
            bytes(i) = payloadByte(start + i)
            i += 1
          }
          Some((Chunk.fromArray(bytes), chunkIndex + 1))
        }
      }
      .flatMap { chunk =>
        pulled.incrementAndGet()
        Stream.fromChunk(chunk)
      }
  }

  private def uploadRoutes(): Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/upload"),
        handler { (request: Request) =>
          responseAsResult {
            val bytes      = request.body.toArray
            var sum        = 0L
            var i          = 0
            while (i < bytes.length) {
              sum += (bytes(i) & 0xff).toLong
              i += 1
            }
            val length     = bytes.length
            val contentLen = request.headers.rawGet("content-length").toOption.getOrElse("-")
            if (length == BigBytes && sum == expectedSum(BigBytes) && contentLen == "-")
              Response.text(s"uploaded:$length:$sum:$contentLen")
            else if (length == BigBytes && sum == expectedSum(BigBytes))
              Response.text(s"uploaded:$length:$sum:$contentLen")
            else Response.text(s"bad-upload:$length:$sum:$contentLen")
          }
        },
      ),
    )

  private def earlyRoutes(): Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/early"),
        handler { (_: Request) =>
          responseAsResult(Response(status = Status.PayloadTooLarge, body = Body.fromString("server-early")))
        },
      ),
      Route(
        RoutePattern(Method.GET, "/ok"),
        handler { (_: Request) => responseAsResult(Response.text("after-early")) },
      ),
    )

  private def withLoomServer(routes: Routes[Any], protocol: Protocol = Protocol.H2C())(
    use: Int => TestResult,
  ): TestResult = {
    val handle =
      LoomServer(Connector(bind = BindAddress.localhost(0), protocol = protocol)).serve(routes, Context.empty)
    try {
      val port = handle.bindings.head.address match {
        case BoundAddress.Tcp(_, value) => value
        case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
      }
      use(port)
    } finally handle.shutdownAndWait()
  }

  private def absUrl(raw: String): URL =
    URL.parse(raw).fold(err => throw new IllegalArgumentException("Invalid test URL: " + err), identity)

  private def isResetFailure(error: Throwable): Boolean =
    error.isInstanceOf[IOException] && Option(error.getMessage).exists(
      _.toLowerCase(java.util.Locale.ROOT).contains("reset"),
    )

  private def waitUntil(what: String, timeoutMs: Long)(condition: => Boolean): Unit = {
    val deadline = java.lang.System.currentTimeMillis() + timeoutMs
    while (!condition && java.lang.System.currentTimeMillis() < deadline) Thread.sleep(10L)
    if (!condition) throw new IllegalStateException(s"Timed out waiting for $what")
  }

  private final case class CapturedRequest(
    path: String,
    contentLength: Option[String],
    dataFrames: Int,
    lastDataEndStream: Boolean,
    bodyLength: Long,
    bodySum: Long,
  )

  private final class StubServer(
    val port: Int,
    val accepted: AtomicInteger,
    val captured: AtomicReference[CapturedRequest],
    val uploadDataSeen: AtomicLong,
    val clientResets: ConcurrentLinkedQueue[java.lang.Integer],
    stop: () => Unit,
  ) {
    def close(): Unit = stop()
  }

  private def withStubServer(
    serverSettings: Int => List[Setting] = _ => Nil,
  )(use: StubServer => TestResult): TestResult = {
    val serverSocket = new ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
    val accepted     = new AtomicInteger(0)
    val captured     = new AtomicReference[CapturedRequest]()
    val uploadSeen   = new AtomicLong(0L)
    val resets       = new ConcurrentLinkedQueue[java.lang.Integer]()
    val running      = new AtomicBoolean(true)
    val acceptor     = Thread
      .ofVirtual()
      .name("streaming-stub-acceptor")
      .start(() => {
        while (running.get()) {
          try {
            val socket = serverSocket.accept()
            val number = accepted.incrementAndGet()
            Thread
              .ofVirtual()
              .name("streaming-stub-conn")
              .start(() => handleStubConnection(socket, number, serverSettings(number), captured, uploadSeen, resets))
          } catch {
            case _: java.net.SocketException => ()
          }
        }
      })
    val stub         = new StubServer(
      serverSocket.getLocalPort,
      accepted,
      captured,
      uploadSeen,
      resets,
      () => {
        running.set(false)
        try serverSocket.close()
        catch { case _: Throwable => () }
        acceptor.join(5000L)
      },
    )
    try use(stub)
    finally stub.close()
  }

  private def handleStubConnection(
    socket: Socket,
    connectionNumber: Int,
    settings: List[Setting],
    captured: AtomicReference[CapturedRequest],
    uploadDataSeen: AtomicLong,
    clientResets: ConcurrentLinkedQueue[java.lang.Integer],
  ): Unit = {
    try {
      socket.setSoTimeout(20000)
      val input      = socket.getInputStream
      val output     = socket.getOutputStream
      val reader     = new StubFrameReader(input)
      readPreface(input)
      var negotiated = false
      while (!negotiated) {
        reader.readFrame() match {
          case Settings(false, _) => negotiated = true
          case _                  => ()
        }
      }
      writeFrame(output, Settings(ack = false, settings))
      writeFrame(output, Settings(ack = true, Nil))
      output.flush()
      val hpack      = new HpackCodec()
      var open       = true
      while (open) {
        try {
          reader.readFrame() match {
            case Headers(streamId, block, endStream, endHeaders, _, _) =>
              val headerBlock =
                if (endHeaders) block
                else block ++ readContinuations(reader, output, streamId)
              val fields = hpack.decode(headerBlock).fold(err => throw new IOException("stub HPACK: " + err), identity)
              val path   = fields.collectFirst { case HeaderField(":path", value, _) => value }.getOrElse("/")
              val contentLen =
                fields.collectFirst { case HeaderField("content-length", value, _) => value }
              path match {
                case "/early-413"         =>
                  sendResponse(output, hpack, streamId, Status.PayloadTooLarge, "early-413-body")
                case "/early-200"         =>
                  sendResponse(output, hpack, streamId, Status.Ok, "early-200-body")
                case "/early-rst"         =>
                  writeFrame(output, RstStream(streamId, H2Error.Code.CANCEL))
                  output.flush()
                case "/retry-header"      =>
                  if (connectionNumber == 1) {
                    writeFrame(output, RstStream(streamId, H2Error.Code.REFUSED_STREAM))
                    output.flush()
                  } else {
                    val result =
                      if (endStream)
                        CapturedRequest(path, contentLen, 0, lastDataEndStream = true, 0L, 0L)
                      else drainUpload(reader, output, streamId, path, contentLen)
                    captured.set(result)
                    sendResponse(output, hpack, streamId, Status.Ok, "retried-ok")
                  }
                case "/capture" | "/echo" =>
                  val result =
                    if (endStream)
                      CapturedRequest(path, contentLen, 0, lastDataEndStream = true, 0L, 0L)
                    else drainUpload(reader, output, streamId, path, contentLen)
                  captured.set(result)
                  val text   =
                    if (path == "/capture") "captured" else result.bodyLength.toString
                  sendResponse(output, hpack, streamId, Status.Ok, text)
                case "/hold"              =>
                  if (endStream) sendResponse(output, hpack, streamId, Status.Ok, "held")
                case _                    =>
                  if (!endStream) {
                    val drained = drainUpload(reader, output, streamId, path, contentLen)
                    val _       = drained
                  }
                  sendResponse(output, hpack, streamId, Status.Ok, "pool-ok")
              }
            case Data(_, data, _, _)                                   =>
              uploadDataSeen.addAndGet(data.length.toLong)
            case RstStream(streamId, _)                                =>
              clientResets.add(streamId)
            case Ping(false, data)                                     =>
              writeFrame(output, Ping(ack = true, data))
              output.flush()
            case Settings(false, _)                                    =>
              writeFrame(output, Settings(ack = true, Nil))
              output.flush()
            case _                                                     => ()
          }
        } catch {
          case _: EOFException                    => open = false
          case _: java.net.SocketTimeoutException => open = false
          case _: java.net.SocketException        => open = false
          case _: IOException                     => open = false
        }
      }
    } catch {
      case _: Throwable => ()
    } finally {
      try socket.close()
      catch { case _: Throwable => () }
    }
  }

  private def drainUpload(
    reader: StubFrameReader,
    output: OutputStream,
    streamId: Int,
    path: String,
    contentLength: Option[String],
  ): CapturedRequest = {
    var total   = 0L
    var sum     = 0L
    var frames  = 0
    var lastEnd = false
    var done    = false
    while (!done) {
      reader.readFrame() match {
        case Data(`streamId`, data, endStream, _)  =>
          val bytes = data.toArray
          var i     = 0
          while (i < bytes.length) {
            sum += (bytes(i) & 0xff).toLong
            i += 1
          }
          total += bytes.length.toLong
          frames += 1
          lastEnd = endStream
          if (bytes.length > 0) {
            writeFrame(output, WindowUpdate(0, bytes.length))
            writeFrame(output, WindowUpdate(streamId, bytes.length))
            output.flush()
          }
          if (endStream) done = true
        case Headers(`streamId`, _, true, _, _, _) =>
          lastEnd = true
          done = true
        case Ping(false, data)                     =>
          writeFrame(output, Ping(ack = true, data))
          output.flush()
        case Settings(false, _)                    =>
          writeFrame(output, Settings(ack = true, Nil))
          output.flush()
        case RstStream(`streamId`, code)           =>
          throw new IOException("stub request reset: " + code)
        case _                                     => ()
      }
    }
    CapturedRequest(path, contentLength, frames, lastEnd, total, sum)
  }

  private def sendResponse(
    output: OutputStream,
    hpack: HpackCodec,
    streamId: Int,
    status: Status,
    text: String,
  ): Unit = {
    val block = hpack.encode(
      List(
        HeaderField(":status", status.code.toString),
        HeaderField("content-type", "text/plain"),
      ),
    )
    writeFrame(output, Headers(streamId, block, endStream = false, endHeaders = true))
    val bytes = text.getBytes(StandardCharsets.UTF_8)
    writeFrame(output, Data(streamId, Chunk.fromArray(bytes), endStream = true))
    output.flush()
  }

  private def readContinuations(
    reader: StubFrameReader,
    output: OutputStream,
    streamId: Int,
  ): Chunk[Byte] = {
    var collected = Chunk.empty[Byte]
    var done      = false
    while (!done) {
      reader.readFrame() match {
        case Continuation(`streamId`, block, endHeaders) =>
          collected = collected ++ block
          if (endHeaders) done = true
        case Ping(false, data)                           =>
          writeFrame(output, Ping(ack = true, data))
          output.flush()
        case _                                           => ()
      }
    }
    collected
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
