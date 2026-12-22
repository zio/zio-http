package zio.http.h2

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import zio.test._

/**
 * Peer SETTINGS_INITIAL_WINDOW_SIZE is the send-side stream window (RFC 9113
 * section 6.5.2). These cells pin the delta arithmetic, negative windows, new
 * streams, parked senders and the overflow guard.
 */
object FlowControllerSettingsSpec extends ZIOSpecDefault {

  override def spec =
    suite("FlowControllerSettingsSpec")(
      test("applies a new initial window to open and future streams") {
        val fc = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.applyInitialWindowSize(4096)
        fc.registerStream(3)
        assertTrue(
          fc.sendInitialWindowSize == 4096,
          fc.streamWindow(1) == 4096,
          fc.streamWindow(3) == 4096,
        )
      },
      test("adjusts open stream windows by the delta without touching the connection window") {
        val fc = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.consumeSendWindow(1, 1000)
        fc.applyInitialWindowSize(1024)
        assertTrue(fc.streamWindow(1) == 24, fc.connectionWindow == 64535)
      },
      test("a decrease may make a stream window negative; a later update wakes the sender") {
        val fc       = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.consumeSendWindow(1, 1000)
        fc.applyInitialWindowSize(0)
        val negative = fc.streamWindow(1)
        val done     = new CountDownLatch(1)
        val started  = new CountDownLatch(1)
        val failed   = new AtomicBoolean(false)
        val thread   = new Thread(() => {
          started.countDown()
          try fc.consumeSendWindow(1, 100, 5000L)
          catch { case _: Throwable => failed.set(true) }
          done.countDown()
        })
        thread.start()
        started.await(1, TimeUnit.SECONDS)
        Thread.sleep(50L)
        fc.applyWindowUpdate(1, 1200)
        val finished = done.await(2, TimeUnit.SECONDS)
        thread.interrupt()
        assertTrue(negative == -1000, finished, !failed.get(), fc.streamWindow(1) == 100)
      },
      test("rejects a window overflow and leaves every window untouched") {
        val fc   = new FlowController(65535, 65535)
        fc.registerStream(1)
        fc.applyWindowUpdate(1, Int.MaxValue - 65535)
        val step =
          try {
            fc.applyInitialWindowSize(Int.MaxValue)
            "no-throw"
          } catch {
            case _: FlowController.FlowControlException => "threw"
          }
        assertTrue(
          step == "threw",
          fc.streamWindow(1) == Int.MaxValue,
          fc.sendInitialWindowSize == 65535,
        )
      },
      test("rejects a negative initial window") {
        val fc   = new FlowController(65535, 65535)
        val step =
          try {
            fc.applyInitialWindowSize(-1)
            "no-throw"
          } catch {
            case _: FlowController.FlowControlException => "threw"
          }
        assertTrue(step == "threw", fc.sendInitialWindowSize == 65535)
      },
    )
}
