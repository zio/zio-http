package zio.http.h2

import zio.test._

/**
 * Unit cells for the consumer-paced receive accounting added for streamed H2
 * request bodies: the connection window is credited for queued bytes, the
 * per-stream window only for pulled bytes, and every byte is credited exactly
 * once.
 */
object FlowControllerStreamingCreditSpec extends ZIOSpecDefault {

  override def spec: Spec[Any, Any] =
    suite("FlowControllerStreamingCreditSpec")(
      test("arrival credits the connection window only; the pull credits the stream window") {
        val fc       = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.markStreaming(1)
        val received = fc.onDataReceived(1, 32768)

        fc.onStreamingDataArrived(32768)
        val connectionIncrement = fc.takeConnectionCredit()
        val secondConnection    = fc.takeConnectionCredit()
        val streamCreditBefore  = fc.pendingStreamCreditBytes(1)

        fc.onStreamingDataPulled(1, 32768, allowStreamCredit = true)
        val streamIncrement = fc.takeStreamCredit(1)
        val receiveWindow   = fc.streamReceiveWindow(1)
        val dequeued        = fc.totalDequeuedBytes

        assertTrue(
          received == FlowController.ReceiveOutcome.Allowed,
          connectionIncrement == 32768,
          secondConnection == 0,
          streamCreditBefore == 0L,
          streamIncrement == 32768,
          receiveWindow == 65535,
          dequeued == 32768L,
        )
      },
      test("bytes queued before the mark are claimed once at the cursor or at teardown") {
        val fc = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        fc.onStreamingDataUncredited(1, 40000)
        fc.markStreaming(1)
        fc.claimStreamingConnectionCredit(1)
        assertTrue(
          fc.takeConnectionCredit() == 40000,
          fc.takeConnectionCredit() == 0,
          fc.pendingStreamCreditBytes(1) == 0L,
        )
      },
      test("teardown credits unclaimed pre-mark bytes exactly once") {
        val fc             = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        fc.onStreamingDataUncredited(1, 40000)
        fc.markStreaming(1)
        val teardownCredit = fc.removeStream(1)
        assertTrue(teardownCredit == 40000, fc.takeConnectionCredit() == 0)
      },
      test("a non-streaming stream never claims the uncredited counter") {
        val fc = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        fc.onStreamingDataUncredited(1, 40000)
        // Buffered dequeue credits both levels, so the stream teardown must not
        // credit the recorded bytes a second time.
        fc.onDataDequeued(1, 40000)
        fc.takeStreamCredit(1)
        fc.takeConnectionCredit()
        assertTrue(fc.removeStream(1) == 0, fc.takeConnectionCredit() == 0)
      },
    )
}
