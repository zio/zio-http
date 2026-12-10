package zio.http.h2

import zio._
import zio.test.TestAspect.sequential
import zio.test._

/**
 * Receive-credit accounting edge cases that used to leak connection window.
 *
 * `onDataReceived` charges the connection window *before* the per-stream
 * verdict. A frame rejected at the stream level (a stream-window overrun) is
 * therefore already paid for at the connection level; the transport must return
 * those bytes to the connection credit pool or every stream reset silently
 * removes connection window until an unrelated frame trips
 * GOAWAY(FLOW_CONTROL_ERROR).
 *
 * The orphan path (DATA for a stream that no longer exists) had the mirror
 * problem: it charged the connection window but discarded the verdict, so a
 * peer could overrun the connection window without the connection noticing.
 */
object H2ReceiveCreditTrueUpSpec extends ZIOSpecDefault {

  private val MiB = 1024 * 1024

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2ReceiveCreditTrueUpSpec")(
      test("a stream-window overrun returns the frame's connection credit and restores the window") {
        val flow = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)
        flow.registerStream(1)

        // 70000 > the 65535 stream window; the connection has 1 MiB of tolerance.
        val outcome = flow.onDataReceived(1, 70000)
        val charged = flow.connectionReceiveWindow

        // The rejected frame is a dequeue-equivalent for the connection level.
        flow.onRejectedData(70000)
        val pending   = flow.pendingConnectionCreditBytes
        val increment = flow.takeConnectionCredit()
        flow.onCreditEmitted(0, increment)

        println(
          s"[H2ReceiveCreditTrueUpSpec] stream-overrun outcome=$outcome charged=$charged " +
            s"pending=$pending increment=$increment restored=${flow.connectionReceiveWindow}",
        )
        assertTrue(
          outcome.streamExceeded,
          !outcome.connectionExceeded,
          charged == FlowController.ConnectionReceiveWindow - 70000,
          pending == 70000L,
          increment == 70000,
          flow.connectionReceiveWindow == FlowController.ConnectionReceiveWindow,
        )
      },
      test("orphan DATA that overruns the connection window is reported as a connection error") {
        val flow = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)

        var sent     = 0
        var outcome  = FlowController.ReceiveOutcome.Allowed
        while (sent < MiB) {
          outcome = flow.onOrphanDataReceived(16384)
          sent += 16384
        }
        // Exactly at zero after 1 MiB; one more byte is the violation.
        val atZero   = flow.connectionReceiveWindow
        val overflow = flow.onOrphanDataReceived(1)

        println(
          s"[H2ReceiveCreditTrueUpSpec] orphan-overrun sent=$sent atZero=$atZero overflow=$overflow " +
            s"window=${flow.connectionReceiveWindow}",
        )
        assertTrue(
          !outcome.connectionExceeded,
          atZero == 0,
          overflow.connectionExceeded,
          flow.connectionReceiveWindow == 0,
        )
      },
      test("orphan DATA inside the window is pooled and restored by the connection credit") {
        val flow = new FlowController(initialConnectionWindow = 65535, initialStreamWindow = 65535)

        val first  = flow.onOrphanDataReceived(32768)
        val second = flow.onOrphanDataReceived(32768)
        val pooled = flow.pendingConnectionCreditBytes
        val credit = flow.takeConnectionCredit()
        flow.onCreditEmitted(0, credit)

        assertTrue(
          !first.connectionExceeded,
          !second.connectionExceeded,
          pooled == 65536L,
          credit == 65536,
          flow.connectionReceiveWindow == FlowController.ConnectionReceiveWindow,
        )
      },
    ) @@ sequential
}
