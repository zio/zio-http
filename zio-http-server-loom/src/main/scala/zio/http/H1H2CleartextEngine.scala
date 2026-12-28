package zio.http

import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentHashMap, Semaphore, TimeUnit}

import zio.blocks.context.Context

import zio.http.h1.H1Transport
import zio.http.h2.{AcceptedConnection, H2Transport, TcpListener}

/**
 * Shared cleartext dispatch engine serving H1 and H2C on one port.
 *
 * Owns a single [[TcpListener]] on a cleartext connector. Each accepted
 * connection passes through the bounded 24-byte
 * [[CleartextPrefaceDispatch.sniff]]: the complete exact preface replays
 * exactly once into the confirmed H2 serving path, diverged bytes replay
 * exactly once into the confirmed strict-H1 path, and malformed near-prefaces,
 * EOF, timeouts, and read failures close before any byte reaches a parser.
 *
 * Admission: at most `connector.maxHalfPrefaceConnections` connections sniff
 * concurrently (a [[Semaphore]] `tryAcquire`, never a wait — excess closes
 * before reading a byte, so half-open preface floods cannot exhaust virtual
 * threads). The permit covers the sniff only: it releases at the decision,
 * before the serving path blocks for the connection lifetime. The sniff
 * deadline is `connector.prefaceTimeoutMs` (one-shot guard, no polling).
 *
 * No wire logic is forked: both serving paths are the same `serveAccepted`
 * methods the standalone transports use. There is no h2c Upgrade on this path:
 * `Upgrade: h2c` request headers are ordinary H1 headers and the H1 engine
 * answers in H1.
 */
private[http] object H1H2CleartextEngine extends HttpServerEngine {

  /**
   * Bounded half-preface admission for one bound listener. Tracks the permits
   * currently held in the sniff so tests (and diagnostics) can await admission
   * deterministically without sleeping; production dispatch only pays one
   * atomic increment/decrement per sniff.
   */
  private final class HalfPrefaceAdmission(max: Int) {
    private val permits    = new Semaphore(max)
    private val active     = new AtomicInteger(0)
    private val monitor    = new Object
    private val maxPermits = max

    def tryAcquire(): Boolean =
      if (permits.tryAcquire()) {
        active.incrementAndGet()
        monitor.synchronized(monitor.notifyAll())
        true
      } else false

    def release(): Unit = {
      // Permit first: awaitActive(0) observes active == 0 only after the
      // semaphore has the permit back, so a waiter that resumes on await(0)
      // can always acquire immediately.
      permits.release()
      active.decrementAndGet()
      monitor.synchronized(monitor.notifyAll())
    }

    def activeCount: Int = active.get()

    def awaitActive(target: Int, timeoutMs: Long): Boolean = {
      val clamped          = math.max(0, math.min(target, maxPermits))
      val deadline         = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(math.max(0L, timeoutMs))
      def reached: Boolean =
        if (clamped == 0) active.get() == 0
        else active.get() >= clamped
      var result           = false
      monitor.synchronized {
        var waiting = true
        while (waiting && !reached) {
          val remaining = deadline - System.nanoTime()
          if (remaining <= 0L) waiting = false
          else {
            val millis = remaining / 1000000L
            val nanos  = (remaining % 1000000L).toInt
            try monitor.wait(millis, nanos)
            catch {
              case _: InterruptedException =>
                Thread.currentThread().interrupt()
                waiting = false
            }
          }
        }
        result = reached
      }
      result
    }
  }

  private val admissions = new ConcurrentHashMap[Int, HalfPrefaceAdmission]()

  /**
   * Sniffs currently holding a half-preface permit on the listener bound to
   * `port`.
   */
  private[http] def activeHalfPrefaces(port: Int): Int =
    Option(admissions.get(port)).fold(0)(_.activeCount)

  /**
   * Waits up to `timeoutMs` for `count` connections to hold half-preface
   * permits on the listener bound to `port`. Returns true when reached.
   */
  private[http] def awaitHalfPrefaces(port: Int, count: Int, timeoutMs: Long): Boolean =
    Option(admissions.get(port)).exists(_.awaitActive(count, timeoutMs))

  override def bind[Ctx](
    routes: Routes[Ctx],
    context: Context[Ctx],
    connector: Connector,
    defectHandler: DefectHandler,
  ): BoundConnectorHandle = {
    connector.validate match {
      case Left(failure) => throw InvalidConnector(failure)
      case Right(_)      => ()
    }
    connector.bind match {
      case BindAddress.Tcp(host, port) =>
        val h1        = new H1Transport(routes, context, connector, defectHandler)
        val h2        = new H2Transport(routes, context, connector, defectHandler)
        val admission = new HalfPrefaceAdmission(connector.maxHalfPrefaceConnections)
        val listener  = new TcpListener(host, port, None, conn => dispatch(conn, connector, h1, h2, admission))
        val bound     = listener.start()
        admissions.put(bound.port, admission)
        BoundConnectorHandle(
          BoundConnector(BoundAddress.Tcp(bound.host, bound.port), connector.protocol),
          () => {
            try {
              h1.closeNow()
              h2.closeAll()
            } finally {
              admissions.remove(bound.port, admission)
              bound.close()
            }
          },
          bound.isRunning,
          bound.stopAccepting,
          () => {
            h1.drain()
            h2.drainAll()
          },
          timeout => {
            val deadline  = System.nanoTime() + timeout.toNanos
            val h1Settled = h1.awaitQuiescent(timeout)
            val remaining = Duration.ofNanos(math.max(0L, deadline - System.nanoTime()))
            val h2Settled = h2.awaitQuiescent(remaining)
            h1Settled && h2Settled
          },
        )
      case BindAddress.Unix(path)      =>
        throw new UnsupportedOperationException("Unix domain sockets are not implemented yet: " + path)
    }
  }

  private def dispatch[Ctx](
    conn: AcceptedConnection,
    connector: Connector,
    h1: H1Transport[Ctx],
    h2: H2Transport[Ctx],
    admission: HalfPrefaceAdmission,
  ): Unit = {
    // Admission cap: excess half-preface connections close before reading.
    if (!admission.tryAcquire()) return
    val outcome =
      try CleartextPrefaceDispatch.sniff(conn.input, connector.prefaceTimeoutMs)
      finally admission.release()
    outcome match {
      case CleartextPrefaceDispatch.SniffOutcome.ToH2(replay) =>
        h2.serveAccepted(conn.copy(input = replay))
      case CleartextPrefaceDispatch.SniffOutcome.ToH1(replay) =>
        h1.serveAccepted(conn.copy(input = replay))
      case CleartextPrefaceDispatch.SniffOutcome.Reject       => ()
    }
  }
}
