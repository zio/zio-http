package zio.http

import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * In-flight connection accounting with signaled quiescence.
 *
 * `enter` on accept and `exit` when the connection handler returns (both
 * exactly once per connection); `awaitEmpty` blocks until the count reaches
 * zero or the timeout elapses. A `ReentrantLock` plus `Condition` wakes waiters
 * the moment the last connection exits — no poll quantum, no sleep.
 */
private[http] final class InFlightTracker {
  private val lock    = new ReentrantLock()
  private val settled = lock.newCondition()
  private var count   = 0

  def enter(): Unit = {
    lock.lock()
    try count += 1
    finally lock.unlock()
  }

  def exit(): Unit = {
    lock.lock()
    try {
      count -= 1
      if (count <= 0) settled.signalAll()
    } finally lock.unlock()
  }

  def active: Int = {
    lock.lock()
    try count
    finally lock.unlock()
  }

  /**
   * Block until the count reaches zero or `timeout` elapses. Returns false on
   * timeout or interrupt (restoring the interrupt flag); never throws.
   */
  def awaitEmpty(timeout: Duration): Boolean = {
    val deadline = System.nanoTime() + timeout.toNanos
    lock.lock()
    try {
      while (count > 0) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) return false
        try settled.await(remaining, TimeUnit.NANOSECONDS)
        catch {
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            return false
        }
      }
      true
    } finally lock.unlock()
  }
}
