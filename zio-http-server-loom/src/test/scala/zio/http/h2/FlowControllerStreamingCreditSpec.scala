package zio.http.h2

import zio.test._

/**
 * Unit cells for the receive-credit accounting of streamed and prefetched H2
 * request bodies: connection credit is settled at arrival/decision time, while
 * per-stream credit stays consumer-paced and every byte is credited exactly
 * once.
 */
object FlowControllerStreamingCreditSpec extends ZIOSpecDefault {

  override def spec: Spec[Any, Any] =
    suite("FlowControllerStreamingCreditSpec")(
      test("a streamed body credits the connection on delivery and the stream on pull") {
        val fc                  = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.markStreaming(1)
        val received            = fc.onDataReceived(1, 32768)
        val deliveryCredited    = fc.onStreamingDelivery(1, 32768)
        val connectionIncrement = fc.takeConnectionCredit()
        val secondConnection    = fc.takeConnectionCredit()
        val streamCreditBefore  = fc.pendingStreamCreditBytes(1)

        fc.onStreamingDataPulled(1, 32768, allowStreamCredit = true)
        val streamIncrement = fc.takeStreamCredit(1)
        val receiveWindow   = fc.streamReceiveWindow(1)
        val dequeued        = fc.totalDequeuedBytes

        assertTrue(
          received == FlowController.ReceiveOutcome.Allowed,
          deliveryCredited,
          connectionIncrement == 32768,
          secondConnection == 0,
          streamCreditBefore == 0L,
          streamIncrement == 32768,
          receiveWindow == 65535,
          dequeued == 32768L,
        )
      },
      test("bytes queued before the streaming mark are claimed once at the cursor") {
        val fc       = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        val deferred = fc.onStreamingDelivery(1, 40000)
        fc.markStreaming(1)
        fc.claimStreamingConnectionCredit(1)
        assertTrue(
          !deferred,
          fc.takeConnectionCredit() == 40000,
          fc.takeConnectionCredit() == 0,
          fc.pendingStreamCreditBytes(1) == 0L,
        )
      },
      test("teardown credits unclaimed pre-mark bytes exactly once") {
        val fc             = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        val deferred       = fc.onStreamingDelivery(1, 40000)
        fc.markStreaming(1)
        val teardownCredit = fc.removeStream(1)
        assertTrue(!deferred, teardownCredit == 40000, fc.takeConnectionCredit() == 0)
      },
      test("teardown of an undecided stream credits queued bytes instead of leaking them") {
        val fc             = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        val deferred       = fc.onStreamingDelivery(1, 40000)
        val teardownCredit = fc.removeStream(1)
        assertTrue(!deferred, teardownCredit == 40000, fc.takeConnectionCredit() == 0)
      },
      test("marking a stream buffered settles queued credit and dequeue does not double-credit") {
        val fc              = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        val deferred        = fc.onStreamingDelivery(1, 40000)
        fc.markBuffered(1)
        val afterMark       = fc.takeConnectionCredit()
        fc.onDataDequeued(1, 40000)
        val streamIncrement = fc.takeStreamCredit(1)
        assertTrue(
          !deferred,
          afterMark == 40000,
          streamIncrement == 40000,
          fc.takeConnectionCredit() == 0,
        )
      },
      test("delivery after the buffered mark credits the connection immediately") {
        val fc       = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.markBuffered(1)
        fc.onDataReceived(1, 40000)
        val credited = fc.onStreamingDelivery(1, 40000)
        val pool     = fc.takeConnectionCredit()
        fc.onDataDequeued(1, 40000)
        assertTrue(credited, pool == 40000, fc.takeConnectionCredit() == 0)
      },
      test("delivery accounting for a stream removed by teardown credits the connection pool immediately") {
        val fc        = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.onDataReceived(1, 40000)
        fc.removeStream(1)
        val streaming = fc.onStreamingDelivery(1, 40000)
        assertTrue(streaming, fc.takeConnectionCredit() == 40000)
      },
    )
}
