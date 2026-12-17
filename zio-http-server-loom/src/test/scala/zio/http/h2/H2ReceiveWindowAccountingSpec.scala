package zio.http.h2

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h2.H2Frame._
import zio.http.ResultType._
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
 * Receive-side flow-control accounting (RFC 9113 section 6.9.1).
 *
 * The server advertises `SETTINGS_INITIAL_WINDOW_SIZE` but historically never
 * enforced or credited a receive window: `FlowController` was send-only. These
 * cells pin the accounting that makes the advertisement real - padded-length
 * arithmetic, never-negative windows, half-threshold credit, teardown true-up,
 * and a bounded footprint against a peer that ignores the window entirely.
 */
object H2ReceiveWindowAccountingSpec extends ZIOSpecDefault {

  private val CountRoutes: Routes[Any] =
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
    suite("H2ReceiveWindowAccountingSpec")(
      test("receive windows start at the advertised stream size and a 1 MiB connection allowance") {
        val flow = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)

        assertTrue(
          FlowController.ConnectionReceiveWindow == 1048576,
          flow.connectionReceiveWindow == 1048576,
          flow.streamReceiveWindow(1) == 65535,
          // The send side is untouched by the receive-window work.
          flow.connectionWindow == 65535,
          flow.streamWindow(1) == 65535,
        )
      },
      test("padded DATA is charged at wire size: payload + pad prefix + padding") {
        val unpadded = Data(1, Chunk.fromArray(Array.fill(10)(0x41.toByte)), endStream = false)
        val padded   = Data(1, Chunk.fromArray(Array.fill(10)(0x41.toByte)), endStream = false, padLength = 5)
        val zeroPad  = Data(1, Chunk.empty, endStream = false, padLength = 0)

        assertTrue(
          FlowController.paddedLength(unpadded) == 10,
          FlowController.paddedLength(padded) == 16,
          FlowController.paddedLength(padded.copy(padLength = 255)) == 266,
          FlowController.paddedLength(zeroPad) == 1,
        )
      },
      test("padded-empty DATA charges the mandatory pad length byte") {
        val flow  = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)
        val frame = Data(1, Chunk.empty, endStream = false, padLength = 0)

        val outcome = flow.onDataReceived(1, FlowController.paddedLength(frame))
        assertTrue(
          !outcome.streamExceeded,
          !outcome.connectionExceeded,
          flow.connectionReceiveWindow == 1048576 - 1,
          flow.streamReceiveWindow(1) == 65534,
        )
      },
      test("a stream window overrun clamps at zero, never goes negative, and is reported") {
        val flow = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)

        val first  = flow.onDataReceived(1, 65535)
        val second = flow.onDataReceived(1, 1)

        assertTrue(
          !first.streamExceeded,
          !first.connectionExceeded,
          flow.streamReceiveWindow(1) == 0,
          second.streamExceeded,
          !second.connectionExceeded,
          flow.streamReceiveWindow(1) == 0,
          flow.connectionReceiveWindow == 1048576 - 65536,
        )
      },
      test("a connection window overrun is reported as a connection error") {
        val flow = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = Int.MaxValue)
        flow.registerStream(1)

        var seen     = false
        var sent     = 0
        while (sent < FlowController.ConnectionReceiveWindow) {
          flow.onDataReceived(1, 16384)
          sent += 16384
        }
        val overflow = flow.onDataReceived(1, 1)
        seen = overflow.connectionExceeded

        assertTrue(
          seen,
          flow.connectionReceiveWindow == 0,
          flow.streamReceiveWindow(1) > 0,
        )
      },
      test("credit is handed out only once half the window is consumed") {
        val streams = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        streams.registerStream(1)

        streams.onDataDequeued(1, FlowController.StreamCreditThreshold.toInt - 1)
        val belowThreshold = streams.takeStreamCredit(1)
        streams.onDataDequeued(1, 1)
        val atThreshold    = streams.takeStreamCredit(1)

        val connection      = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        connection.onOrphanDataReceived(FlowController.ConnectionCreditThreshold.toInt - 1)
        val connectionBelow = connection.takeConnectionCredit()
        connection.onOrphanDataReceived(1)
        val connectionAt    = connection.takeConnectionCredit()
        connection.onCreditEmitted(0, connectionAt)

        assertTrue(
          belowThreshold == 0,
          atThreshold == FlowController.StreamCreditThreshold.toInt,
          connectionBelow == 0,
          connectionAt == FlowController.ConnectionCreditThreshold.toInt,
          // Emitting the increment restores exactly the window the charged
          // bytes consumed: charged == credited, so the window is whole again.
          connection.connectionReceiveWindow == FlowController.ConnectionReceiveWindow,
          connection.totalConnectionCreditedBytes <= connection.totalDequeuedBytes,
        )
      },
      test("removeStream returns received-but-uncredited bytes to the connection pool") {
        val flow = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)

        // One dequeued frame below the stream threshold: no stream-level credit
        // is owed, and the stream is torn down before it can ever be.
        flow.onDataDequeued(1, 10000)
        val owed        = flow.removeStream(1)
        val leftover    = flow.pendingStreamCreditBytes(1)
        val pooledAfter = flow.pendingConnectionCreditBytes

        // The true-up pooled those bytes: the next connection threshold check
        // converts them into a connection-level increment instead of losing
        // them with the dead stream's window.
        flow.onOrphanDataReceived(FlowController.ConnectionCreditThreshold.toInt - 10000)
        val connectionIncrement = flow.takeConnectionCredit()

        assertTrue(
          leftover == 0L,
          pooledAfter == 10000L,
          owed == 0,
          connectionIncrement == FlowController.ConnectionCreditThreshold.toInt,
        )
      },
      test("credited bytes never exceed consumed bytes") {
        val flow                = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)
        var emitted             = 0L
        var round               = 0
        while (round < 3) {
          flow.onDataDequeued(1, FlowController.StreamCreditThreshold.toInt)
          val increment = flow.takeStreamCredit(1)
          flow.onCreditEmitted(1, increment)
          emitted += increment.toLong
          round += 1
        }
        val restoredWindow      = flow.streamReceiveWindow(1)
        flow.removeStream(1)
        val connectionIncrement = flow.takeConnectionCredit()
        flow.onCreditEmitted(0, connectionIncrement)

        assertTrue(
          // Credit is per level: a consumed byte is credited once at stream
          // level and once at connection level, never more.
          flow.totalStreamCreditedBytes <= flow.totalDequeuedBytes,
          flow.totalConnectionCreditedBytes <= flow.totalDequeuedBytes,
          flow.totalStreamCreditedBytes == emitted,
          flow.totalConnectionCreditedBytes == connectionIncrement.toLong,
          flow.totalDequeuedBytes == 3L * FlowController.StreamCreditThreshold,
          restoredWindow == 65535,
        )
      },
      test("a compliant peer inside the advertised window is served, never reset") {
        withServer { port =>
          ZIO.attemptBlocking {
            val client = new H2RawWindowClient(port)
            try {
              val outcome = client.upload("/count", Chunk.fromArray(Array.fill(32768)(0x41.toByte)), streamId = 1)
              assertTrue(
                outcome.completed,
                outcome.status == 200,
                outcome.bodyText == "32768",
                client.resets.isEmpty,
                client.goAway.isEmpty,
                client.advertisedInitialWindowSize == 65535L,
              )
            } finally client.close()
          }
        }
      },
      test("a peer flooding past the advertised window is reset and cannot grow receive memory") {
        withServer { port =>
          ZIO.attemptBlocking {
            // The client deliberately ignores the window and pushes 4 MiB in
            // 16 KiB frames, reusing one buffer so the client itself never
            // materialises the flood.
            val frameBytes  = Chunk.fromArray(Array.fill(16384)(0x5a.toByte))
            val floodFrames = 256
            resetHeapPeaks()
            val client      = new H2RawWindowClient(port)
            try {
              client.sendUncheckedHeaders("POST", "/count", streamId = 1, endStream = false)
              var index      = 0
              var writeError = false
              while (index < floodFrames && !writeError) {
                writeError =
                  try {
                    client.sendUnchecked(
                      Data(streamId = 1, data = frameBytes, endStream = index == floodFrames - 1),
                    )
                    false
                  } catch {
                    case _: java.io.IOException => true
                  }
                index += 1
              }
              // The reset only becomes visible once the client reads frames.
              client.readUntilQuiet(300)
              val resetCode  = client.resetFor(1)
              val goAway     = client.goAway
              val survived   =
                try {
                  val sibling = client.get("/", streamId = 3)
                  sibling.completed && sibling.status == 200
                } catch {
                  case _: java.io.IOException => false
                }
              val peak       = peakHeapBytes()
              println(
                s"[H2ReceiveWindowAccountingSpec] flood frames=$index reset=$resetCode goAway=$goAway " +
                  s"siblingServed=$survived peakOldGenDelta=$peak",
              )
              assertTrue(
                resetCode.contains(H2Error.Code.FLOW_CONTROL_ERROR),
                // Either the connection survived (its window was credited back)
                // or it was correctly torn down; both are bounded outcomes.
                survived || goAway.exists(_._2 == H2Error.Code.FLOW_CONTROL_ERROR),
                peak < 2L * 1024L * 1024L,
              )
            } finally client.close()
          }
        }
      },
    ) @@ sequential

  private def withServer[R](use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          ServerHandle.live(
            List(
              new H2Transport(
                CountRoutes,
                Context.empty,
                Connector(bind = BindAddress.localhost(0)),
                DefectHandler.default,
              )
                .start(),
            ),
          ),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, value) => value
          case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
        }
        use(port)
      }

  // ─── heap sampling (same technique as StreamingBodySpec) ──────────────────

  private def resetHeapPeaks(): Unit = {
    java.lang.System.gc()
    Thread.sleep(200L)
    val pools = java.lang.management.ManagementFactory.getMemoryPoolMXBeans
    val it    = pools.iterator()
    while (it.hasNext) {
      val pool = it.next()
      try pool.resetPeakUsage()
      catch { case _: UnsupportedOperationException => () }
    }
    oldGenBaseline = oldGenUsedBytes()
  }

  private var oldGenBaseline: Long = 0L

  private def peakHeapBytes(): Long = oldGenPeakBytes() - oldGenBaseline

  private def oldGenPeakBytes(): Long = {
    var peak = 0L
    val it   = oldGenPools().iterator
    while (it.hasNext) peak += it.next().getPeakUsage.getUsed
    peak
  }

  private def oldGenUsedBytes(): Long = {
    var used = 0L
    val it   = oldGenPools().iterator
    while (it.hasNext) used += it.next().getUsage.getUsed
    used
  }

  private def oldGenPools(): List[java.lang.management.MemoryPoolMXBean] = {
    val out = List.newBuilder[java.lang.management.MemoryPoolMXBean]
    val it  = java.lang.management.ManagementFactory.getMemoryPoolMXBeans.iterator()
    while (it.hasNext) {
      val pool = it.next()
      val name = pool.getName
      if (pool.getType == java.lang.management.MemoryType.HEAP && (name.contains("Old") || name.contains("Tenured")))
        out += pool
    }
    out.result()
  }
}
