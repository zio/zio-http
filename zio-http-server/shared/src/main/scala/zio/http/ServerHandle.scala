package zio.http

import java.time.Duration
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/**
 * Handle to a running server.
 *
 * Shutdown is graceful by default: [[shutdown]] stops accepting new
 * connections, drains in-flight requests with a bounded timeout (30 seconds
 * unless configured on the server or passed to `shutdown(timeout)`), and then
 * force-closes any survivors. [[awaitShutdown]] blocks until the terminal state
 * is reached, and [[shutdownAndWait]] combines both. [[shutdownNow]] skips the
 * drain phase and force-closes every binding immediately. Shutdown is
 * idempotent and safe from concurrent callers.
 *
 * `close()` is a graceful alias for [[shutdownAndWait]].
 */
sealed abstract class ServerHandle extends AutoCloseable {
  def bindings: List[BoundConnector]
  def isRunning: Boolean

  /** Begin graceful shutdown with the server's configured default timeout. */
  def shutdown(): Unit

  /**
   * Begin graceful shutdown with an explicit bounded drain timeout. A negative
   * timeout is rejected with [[IllegalArgumentException]].
   */
  def shutdown(timeout: Duration): Unit

  /** Begin immediate force-close shutdown without a drain phase. */
  def shutdownNow(): Unit

  /** Block until the handle reaches its terminal state. */
  def awaitShutdown(): Unit

  /**
   * Block up to `timeout` for the terminal state; returns true when reached.
   */
  def awaitShutdown(timeout: Duration): Boolean

  /** Errors observed while draining or closing connectors, if any. */
  def drainErrors: List[Throwable] = Nil

  def shutdownAndWait(): Unit = {
    shutdown()
    awaitShutdown()
  }

  def shutdownAndWait(timeout: Duration): Unit = {
    shutdown(timeout)
    awaitShutdown()
  }

  def shutdownNowAndWait(): Unit = {
    shutdownNow()
    awaitShutdown()
  }

  def registerShutdownHook(): this.type = {
    Runtime.getRuntime.addShutdownHook(new Thread(() => shutdownAndWait()))
    this
  }

  override def close(): Unit = shutdownAndWait()
}

case class BoundConnector(address: BoundAddress, protocol: Protocol)

sealed trait BoundAddress
object BoundAddress {
  case class Tcp(host: String, port: Int)   extends BoundAddress
  case class Unix(path: java.nio.file.Path) extends BoundAddress
}

/**
 * One bound connector's lifecycle hooks.
 *
 * @param close0
 *   Immediate force-close: stops accepting, force-closes live connections and
 *   releases the listener binding. Idempotent.
 * @param isRunning0
 *   Listener liveness probe.
 * @param stopAccepting0
 *   Stop accepting new connections while established ones stay alive.
 * @param drain0
 *   Begin protocol drain (idle H1 connections close; H2 connections send GOAWAY
 *   and finish in-flight streams).
 * @param awaitQuiescent0
 *   Wait up to the timeout for in-flight connections to settle.
 */
private[http] final case class BoundConnectorHandle(
  binding: BoundConnector,
  close0: () => Unit,
  isRunning0: () => Boolean,
  stopAccepting0: () => Unit = () => (),
  drain0: () => Unit = () => (),
  awaitQuiescent0: Duration => Boolean = _ => true,
)

private[http] object ServerHandle {

  /** Default graceful shutdown drain timeout: 30 seconds. */
  val DefaultShutdownTimeout: Duration = Duration.ofSeconds(30)

  private val DrainJoinGraceNanos = TimeUnit.SECONDS.toNanos(2)

  def validateTimeout(timeout: Duration): Unit = {
    if (timeout == null)
      throw new IllegalArgumentException("shutdown timeout must not be null")
    if (timeout.isNegative)
      throw new IllegalArgumentException("shutdown timeout must be non-negative: " + timeout)
  }

  def live(bound: List[BoundConnectorHandle]): ServerHandle =
    live(bound, DefaultShutdownTimeout)

  def live(bound: List[BoundConnectorHandle], defaultTimeout: Duration): ServerHandle = {
    validateTimeout(defaultTimeout)
    new LiveServerHandle(bound, defaultTimeout)
  }

  private final class LiveServerHandle(bound: List[BoundConnectorHandle], defaultTimeout: Duration)
      extends ServerHandle {
    private val shutdownStarted                      = new AtomicBoolean(false)
    private val forceCloseRequested                  = new AtomicBoolean(false)
    private val terminated                           = new CountDownLatch(1)
    private val errors                               = new ConcurrentLinkedQueue[Throwable]()
    @volatile private var drainWorkers: List[Thread] = Nil

    override def bindings: List[BoundConnector] = bound.map(_.binding)

    override def isRunning: Boolean = !shutdownStarted.get() && bound.forall(_.isRunning0())

    override def drainErrors: List[Throwable] = errors.asScala.toList

    override def shutdown(): Unit = shutdown(defaultTimeout)

    override def shutdown(timeout: Duration): Unit = {
      ServerHandle.validateTimeout(timeout)
      if (shutdownStarted.compareAndSet(false, true)) {
        // Stop accepting and begin protocol drain synchronously so new
        // connections are refused and H2 GOAWAY/H1 drain mode are observable as
        // soon as shutdown() returns; the bounded wait/force-close runs
        // asynchronously and awaitShutdown() blocks until it terminates.
        stopAcceptingAll()
        startDrainingAll()
        startDrainOrchestration(timeout)
      }
    }

    override def shutdownNow(): Unit = {
      forceCloseRequested.set(true)
      if (shutdownStarted.compareAndSet(false, true)) {
        try forceCloseAll()
        finally terminated.countDown()
      } else {
        // A graceful shutdown is already in progress: force-close everything so
        // its drain workers observe quiescence and terminate promptly.
        forceCloseAll()
        drainWorkers.foreach(_.interrupt())
      }
    }

    override def awaitShutdown(): Unit = {
      terminated.await()
      ()
    }

    override def awaitShutdown(timeout: Duration): Boolean = {
      ServerHandle.validateTimeout(timeout)
      terminated.await(timeout.toNanos, TimeUnit.NANOSECONDS)
    }

    private def stopAcceptingAll(): Unit = {
      if (bound.isEmpty) return
      val finished = new CountDownLatch(bound.size)
      bound.foreach { handle =>
        Thread
          .ofVirtual()
          .name("zio-http-stop-accepting")
          .start(() => {
            try handle.stopAccepting0()
            catch { case NonFatal(error) => errors.add(error) }
            finally finished.countDown()
          })
      }
      try finished.await()
      catch {
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
        // Proceed to drain/force-close even if the stopper was interrupted.
      }
    }

    private def startDrainingAll(): Unit = {
      if (bound.isEmpty) return
      val finished = new CountDownLatch(bound.size)
      bound.foreach { handle =>
        Thread
          .ofVirtual()
          .name("zio-http-start-drain")
          .start(() => {
            try handle.drain0()
            catch { case NonFatal(error) => errors.add(error) }
            finally finished.countDown()
          })
      }
      try finished.await()
      catch {
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
      }
    }

    private def startDrainOrchestration(timeout: Duration): Unit =
      Thread
        .ofVirtual()
        .name("zio-http-shutdown")
        .start(() => {
          try drainAndForceClose(timeout)
          finally terminated.countDown()
        })

    private def drainAndForceClose(timeout: Duration): Unit = {
      val deadline = System.nanoTime() + timeout.toNanos
      val workers  = bound.map { handle =>
        Thread
          .ofVirtual()
          .name("zio-http-drain")
          .start(() => {
            try {
              if (!forceCloseRequested.get()) {
                val remaining = Duration.ofNanos(math.max(0L, deadline - System.nanoTime()))
                handle.awaitQuiescent0(remaining)
              }
            } catch {
              case _: InterruptedException =>
                Thread.currentThread().interrupt()
              case NonFatal(error)         =>
                errors.add(error)
            }
          })
      }
      drainWorkers = workers

      workers.foreach { worker =>
        val remaining = deadline - System.nanoTime()
        if (remaining > 0L) {
          try TimeUnit.NANOSECONDS.timedJoin(worker, remaining)
          catch {
            case _: InterruptedException => Thread.currentThread().interrupt()
          }
        }
      }
      if (forceCloseRequested.get()) {
        // Interrupt any worker still waiting after an explicit shutdownNow.
        workers.foreach(_.interrupt())
      }

      // Force-close every connector that did not confirm quiescence (including
      // any worker still running past the deadline), then release all listener
      // resources. close0 is idempotent, so closing a drained connector only
      // releases its already-stopped listener binding.
      forceCloseAll()

      // Give drain workers a bounded grace to observe force-close/quiescence.
      val graceDeadline = System.nanoTime() + DrainJoinGraceNanos
      workers.foreach { worker =>
        val remaining = graceDeadline - System.nanoTime()
        if (remaining > 0L) {
          try TimeUnit.NANOSECONDS.timedJoin(worker, remaining)
          catch {
            case _: InterruptedException => Thread.currentThread().interrupt()
          }
        }
      }
      workers.filter(_.isAlive).foreach(_.interrupt())
    }

    private def forceCloseAll(): Unit = {
      if (bound.isEmpty) return
      val workers  = bound.map { handle =>
        Thread
          .ofVirtual()
          .name("zio-http-force-close")
          .start(() => closeOne(handle))
      }
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
      workers.foreach { worker =>
        val remaining = deadline - System.nanoTime()
        if (remaining > 0L) {
          try TimeUnit.NANOSECONDS.timedJoin(worker, remaining)
          catch {
            case _: InterruptedException => Thread.currentThread().interrupt()
          }
        }
      }
      workers.filter(_.isAlive).foreach(_.interrupt())
    }

    private def closeOne(handle: BoundConnectorHandle): Unit =
      try handle.close0()
      catch { case NonFatal(error) => errors.add(error) }
  }
}
