package zio.http.h1

import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import zio._
import zio.test._

/**
 * Unit proof for [[H1Transport.armDeadline]]: a firing deadline closes the
 * guarded stream (which unblocks the pending read and ends the turn), while a
 * cancelled deadline leaves the stream untouched even past its would-be expiry.
 */
object H1DeadlineSpec extends ZIOSpecDefault {

  override def spec: Spec[TestEnvironment, Any] =
    suite("H1DeadlineSpec")(
      test("a firing deadline closes the guarded stream and unblocks its read") {
        ZIO.attemptBlocking {
          val stream = new CloseUnblockingStream
          val fired  = new AtomicBoolean(false)
          H1Transport.armDeadline(
            50L,
            () => {
              fired.set(true)
              stream.close()
            },
          )
          // Blocks until the deadline closes the stream; the close must wake it.
          val read   = stream.read()
          assertTrue(fired.get(), stream.isClosed, read == -1)
        }
      },
      test("a cancelled deadline never fires") {
        ZIO.attemptBlocking {
          val fired  = new CountDownLatch(1)
          val cancel = H1Transport.armDeadline(100L, () => fired.countDown())
          cancel()
          // Wait past the would-be deadline: the task was removed on cancel.
          assertTrue(!fired.await(500L, TimeUnit.MILLISECONDS))
        }
      },
    )

  /** A blocking input stream whose only wake-up path is [[close]]. */
  private final class CloseUnblockingStream extends InputStream {
    private val closed = new AtomicBoolean(false)
    private val wake   = new CountDownLatch(1)

    def isClosed: Boolean = closed.get()

    override def read(): Int = {
      try wake.await()
      catch { case _: InterruptedException => Thread.currentThread().interrupt() }
      -1
    }

    override def close(): Unit = {
      closed.set(true)
      wake.countDown()
    }
  }
}
