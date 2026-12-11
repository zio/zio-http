package zio.http.h2

import zio._
import zio.test.TestAspect.sequential
import zio.test._

/**
 * Concurrency invariants of the receive-credit bookkeeping, at the
 * `FlowController` level and with no sockets, threads or timers.
 *
 * The multiplexed case is the one that used to break: the connection window is
 * one shared budget while the per-stream windows are independent, so two
 * streams that charge and release credit at different rates must still leave
 * both levels correct. A wire-level cell would exercise this only by racing a
 * real peer; these cells make the same four invariants deterministic:
 *
 * (a) stream windows are independent - charging stream A never moves B's; (b)
 * the connection pool is shared and monotone between claims; (c) no window ever
 * goes negative; (d) a slow stream's unconsumed bytes never withhold connection
 * credit that a fast sibling already released.
 *
 * Each cell asserts exact byte values, so it fails for the accounting bug it
 * names - not just for a stall. The companion wire cell
 * (`H2FlowControlConformanceSpec`, "four concurrent 256 KiB uploads") stays
 * behind `H2_LOAD_FULL`: this suite is what CI runs on every PR.
 */
object H2ReceiveConcurrencySpec extends ZIOSpecDefault {

  private val Frame         = 16384
  private val InitialWindow = H2Settings.DefaultInitialWindowSize.toInt
  private val ConnectionCap = FlowController.ConnectionReceiveWindow
  private val HalfWindow    = FlowController.StreamCreditThreshold.toInt

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2ReceiveConcurrencySpec")(
      test("two streams charge and release independently while the connection pool is shared and monotone") {
        val flow = new FlowController(initialConnectionWindow = InitialWindow, initialStreamWindow = InitialWindow)
        flow.registerStream(1) // A
        flow.registerStream(3) // B

        val startConnection = flow.connectionReceiveWindow
        val startA          = flow.streamReceiveWindow(1)
        val startB          = flow.streamReceiveWindow(3)

        // A sends one frame: only A's stream window and the shared connection
        // window may move.
        val chargeA = flow.onDataReceived(1, Frame)
        val aAfterA = flow.streamReceiveWindow(1)
        val bAfterA = flow.streamReceiveWindow(3)
        val connA   = flow.connectionReceiveWindow

        // B sends one frame: the mirror image; A must not move.
        val chargeB = flow.onDataReceived(3, Frame)
        val aAfterB = flow.streamReceiveWindow(1)
        val bAfterB = flow.streamReceiveWindow(3)
        val connB   = flow.connectionReceiveWindow

        // Both are dequeued: the pool is shared, so it accumulates both frames
        // monotonically and only a claim drains it.
        flow.onDataDequeued(1, Frame)
        val pooledAfterA     = flow.pendingConnectionCreditBytes
        flow.onDataDequeued(3, Frame)
        val pooledAfterBoth  = flow.pendingConnectionCreditBytes
        val claim            = flow.takeConnectionCredit()
        flow.onCreditEmitted(0, claim)
        val pooledAfterClaim = flow.pendingConnectionCreditBytes

        // Half a window per stream was consumed, but the claim is per stream and
        // needs `HalfWindow` bytes each: neither stream is due yet.
        val streamClaimA = flow.takeStreamCredit(1)
        val streamClaimB = flow.takeStreamCredit(3)

        println(
          s"[H2ReceiveConcurrencySpec] independence start=($startA,$startB,$startConnection) " +
            s"afterA=($aAfterA,$bAfterA,$connA) afterB=($aAfterB,$bAfterB,$connB) " +
            s"pool=($pooledAfterA,$pooledAfterBoth,$pooledAfterClaim) claim=$claim " +
            s"streamClaims=($streamClaimA,$streamClaimB)",
        )
        assertTrue(
          // (a) independence: A's charge moves only A, B's only B.
          chargeA == FlowController.ReceiveOutcome.Allowed,
          chargeB == FlowController.ReceiveOutcome.Allowed,
          aAfterA == startA - Frame,
          bAfterA == startB,
          aAfterB == startA - Frame,
          bAfterB == startB - Frame,
          // (b) the connection window is shared: both charges land on it, and
          // the pool grows only from dequeues.
          connA == startConnection - Frame,
          connB == startConnection - 2 * Frame,
          pooledAfterA == Frame.toLong,
          pooledAfterBoth == 2L * Frame,
          // One claim drains everything pooled and restores the shared window.
          claim == 2 * Frame,
          pooledAfterClaim == 0L,
          flow.connectionReceiveWindow == startConnection,
          // Per-stream credit is independent of the connection claim.
          streamClaimA == 0,
          streamClaimB == 0,
          // (c) no window went negative anywhere.
          List(1, 3).forall(flow.streamReceiveWindow(_) >= 0),
          flow.connectionReceiveWindow >= 0,
        )
      },
      test("a fast stream's dequeue credit is not withheld by a slow sibling's unconsumed bytes") {
        val flow = new FlowController(initialConnectionWindow = InitialWindow, initialStreamWindow = InitialWindow)
        flow.registerStream(1) // A: drained as fast as it arrives
        flow.registerStream(3) // B: charged once, never consumed

        val startConnection = flow.connectionReceiveWindow
        val startB          = flow.streamReceiveWindow(3)

        // Both streams are charged at the connection level before either is
        // consumed - this is the multiplexed case.
        flow.onDataReceived(1, Frame)
        flow.onDataReceived(3, Frame)
        val connCharged = flow.connectionReceiveWindow

        // A is consumed twice (its own two frames); B is never consumed.
        flow.onDataDequeued(1, Frame)
        val pooledBelowThreshold = flow.pendingConnectionCreditBytes
        flow.onDataReceived(1, Frame)
        flow.onDataDequeued(1, Frame)
        val claim                = flow.takeConnectionCredit()
        flow.onCreditEmitted(0, claim)
        val connAfter            = flow.connectionReceiveWindow

        println(
          s"[H2ReceiveConcurrencySpec] decoupling start=$startConnection charged=$connCharged " +
            s"pooledBelowThreshold=$pooledBelowThreshold claim=$claim after=$connAfter " +
            s"bWindow=$startB->${flow.streamReceiveWindow(3)} pending=${flow.pendingConnectionCreditBytes}",
        )
        assertTrue(
          // B's frame was charged up front ...
          connCharged == startConnection - 2 * Frame,
          // ... a single 16 KiB dequeue is below the half-window threshold ...
          pooledBelowThreshold == Frame.toLong,
          // ... and A's own two frames are enough to return the full increment.
          claim == 2 * Frame,
          // (d) The shared window is short by exactly B's unconsumed frame - the
          // fast sibling's credit is not withheld, and the slow stream is not
          // over-credited from A's consumption either.
          connAfter == startConnection - Frame,
          // B's stream window never moved: consumption is per stream.
          flow.streamReceiveWindow(3) == startB - Frame,
          flow.pendingConnectionCreditBytes == 0L,
          // (c) no window went negative.
          List(1, 3).forall(flow.streamReceiveWindow(_) >= 0),
          flow.connectionReceiveWindow >= 0,
        )
      },
      test("per-stream credit restores only that stream's window and never the connection window") {
        val flow = new FlowController(initialConnectionWindow = InitialWindow, initialStreamWindow = InitialWindow)
        flow.registerStream(1)

        val startConnection = flow.connectionReceiveWindow
        val startStream     = flow.streamReceiveWindow(1)

        // Two frames: 32768 bytes is exactly the per-stream half-window
        // threshold, so the stream claim becomes due.
        flow.onDataReceived(1, Frame)
        flow.onDataDequeued(1, Frame)
        val belowThreshold = flow.takeStreamCredit(1)
        flow.onDataReceived(1, Frame)
        flow.onDataDequeued(1, Frame)
        val connBefore     = flow.connectionReceiveWindow
        val streamClaim    = flow.takeStreamCredit(1)
        val connAfter      = flow.connectionReceiveWindow
        flow.onCreditEmitted(1, streamClaim)
        val streamAfter    = flow.streamReceiveWindow(1)

        println(
          s"[H2ReceiveConcurrencySpec] stream-credit start=($startStream,$startConnection) " +
            s"belowThreshold=$belowThreshold claim=$streamClaim streamAfter=$streamAfter " +
            s"connection=$connBefore->$connAfter pendingConnection=${flow.pendingConnectionCreditBytes}",
        )
        assertTrue(
          // Half a window is not yet due; a whole one is.
          belowThreshold == 0,
          streamClaim == HalfWindow,
          // The stream window is whole again ...
          streamAfter == startStream,
          // ... while the connection window is untouched by stream credit: the
          // two levels are credited from separate pools.
          connBefore == startConnection - 2 * Frame,
          connAfter == connBefore,
          flow.connectionReceiveWindow >= 0,
        )
      },
    ) @@ sequential
}
