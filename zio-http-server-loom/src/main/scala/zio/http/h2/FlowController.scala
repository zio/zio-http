/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package zio.http.h2

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import java.util.concurrent.locks.{Condition, ReentrantLock}
import java.util.concurrent.TimeUnit

/**
 * Tracks HTTP/2 flow-control windows (RFC 9113 section 6.9): one
 * connection-level window plus one per-stream window, in both directions.
 *
 * Send side: `consumeSendWindow` parks the calling Loom virtual thread on a
 * Condition under backpressure (no spin, no ZIO fiber involved). The park is
 * always bounded (see `DefaultSendWindowTimeoutMs`): apart from WINDOW_UPDATE
 * and `removeStream` there is no other external signaler, so an unbounded wait
 * would let a dead peer park a virtual thread forever. On expiry the waiter
 * gets a [[FlowController.FlowControlTimeout]] and the caller is expected to
 * reset the stream; windows are untouched.
 *
 * Receive side: the connection window
 * ([[FlowController.ConnectionReceiveWindow]], announced with a
 * connection-level WINDOW_UPDATE at setup) and each stream's advertised
 * `INITIAL_WINDOW_SIZE` are charged on arrival ([[onDataReceived]]) and
 * credited back when the transport dequeues the bytes ([[onDataDequeued]]) -
 * never when a handler looks at the body, so a slow handler cannot stall an
 * upload. Credit is only handed out once half a window has been consumed; the
 * emitted increment restores the internal window ([[onCreditEmitted]]), so the
 * window never runs ahead of what the peer was told. Windows are never allowed
 * to go negative: an overrun clamps to zero and is reported to the caller,
 * which resets the stream or fails the connection.
 *
 * jvm-perf notes: the wait stays a Condition park (no spinning); lengths and
 * deadlines are primitive `long`/`int` (no boxing); the hot consume/charge
 * paths make no megamorphic calls; `ReceiveOutcome.Allowed` is a shared
 * singleton, so the common "frame fits" path allocates nothing.
 */
final class FlowController(initialConnectionWindow: Int, initialStreamWindow: Int) {
  FlowController.requireValidInitialWindow(initialConnectionWindow, "connection")
  FlowController.requireValidInitialWindow(initialStreamWindow, "stream")

  private val lock                    = new ReentrantLock(true)
  private val connectionUpdated       = lock.newCondition()
  private val connectionWindowValue   = new AtomicInteger(initialConnectionWindow)
  private val streamStates            = new ConcurrentHashMap[Int, FlowController.StreamState]()
  private val connectionReceiveValue  = new AtomicInteger(FlowController.ConnectionReceiveWindow)
  private val connectionCreditPool    = new AtomicLong(0L)
  private val totalDequeued           = new AtomicLong(0L)
  private val totalStreamCredited     = new AtomicLong(0L)
  private val totalConnectionCredited = new AtomicLong(0L)

  def connectionWindow: Int = connectionWindowValue.get()

  /** Remaining connection *receive* window, in bytes. */
  def connectionReceiveWindow: Int = connectionReceiveValue.get()

  def streamWindow(streamId: Int): Int = {
    val state = streamStates.get(streamId)
    if (state.eq(null)) throw new NoSuchElementException("Unknown HTTP/2 stream: " + streamId)
    state.window.get()
  }

  /** Remaining *receive* window of `streamId`, in bytes. */
  def streamReceiveWindow(streamId: Int): Int = {
    val state = streamStates.get(streamId)
    if (state.eq(null)) throw new NoSuchElementException("Unknown HTTP/2 stream: " + streamId)
    state.receiveWindow.get()
  }

  /**
   * Charges one inbound DATA frame to the connection and per-stream receive
   * windows. `paddedLength` is the frame's wire size
   * ([[FlowController.paddedLength]]): padding consumes flow-control window
   * exactly like payload bytes (RFC 9113 section 6.9.1). A stream that has
   * already been removed (a reset race) is charged at the connection level
   * only.
   */
  def onDataReceived(streamId: Int, paddedLength: Int): FlowController.ReceiveOutcome = {
    if (paddedLength <= 0) return FlowController.ReceiveOutcome.Allowed
    val connectionOk = FlowController.charge(connectionReceiveValue, paddedLength)
    val state        = streamStates.get(streamId)
    val streamOk     = if (state.eq(null)) true else FlowController.charge(state.receiveWindow, paddedLength)
    if (connectionOk && streamOk) FlowController.ReceiveOutcome.Allowed
    else new FlowController.ReceiveOutcome(streamExceeded = !streamOk, connectionExceeded = !connectionOk)
  }

  /**
   * Records inbound DATA that has left the mux queue and is being consumed by
   * the stream's body assembler. Credit is computed at this dequeue point, not
   * at handler consumption: a handler that is slow to look at the bytes must
   * not stall the peer's window.
   */
  def onDataDequeued(streamId: Int, paddedLength: Int): Unit = {
    if (paddedLength <= 0) return
    totalDequeued.addAndGet(paddedLength.toLong)
    val state = streamStates.get(streamId)
    if (state.eq(null)) connectionCreditPool.addAndGet(paddedLength.toLong)
    else state.credit.addAndGet(paddedLength.toLong)
  }

  /**
   * DATA that was drained instead of delivered (the stream was reset or already
   * closed). Only the connection window applies; the bytes are consumed by the
   * drain, so they are credited back to the connection pool immediately.
   */
  def onOrphanDataReceived(paddedLength: Int): Unit = {
    if (paddedLength <= 0) return
    totalDequeued.addAndGet(paddedLength.toLong)
    FlowController.charge(connectionReceiveValue, paddedLength)
    connectionCreditPool.addAndGet(paddedLength.toLong)
  }

  /**
   * Returns the per-stream WINDOW_UPDATE increment owed once at least half the
   * advertised receive window has been consumed, or 0. The credited bytes move
   * to the connection pool. The caller emits the increment and then calls
   * [[onCreditEmitted]]; if the frame cannot be sent the bytes stay pooled at
   * the connection level.
   */
  def takeStreamCredit(streamId: Int): Int = {
    val state = streamStates.get(streamId)
    if (state.eq(null)) 0
    else {
      val pending = state.credit.get()
      if (pending < FlowController.StreamCreditThreshold) 0
      else if (state.credit.compareAndSet(pending, 0L)) {
        connectionCreditPool.addAndGet(pending)
        FlowController.toIncrement(pending)
      } else takeStreamCredit(streamId)
    }
  }

  /**
   * Returns the connection WINDOW_UPDATE increment owed once half a window is
   * consumed, or 0.
   */
  def takeConnectionCredit(): Int = {
    val pending = connectionCreditPool.get()
    if (pending < FlowController.ConnectionCreditThreshold) 0
    else if (connectionCreditPool.compareAndSet(pending, 0L)) FlowController.toIncrement(pending)
    else takeConnectionCredit()
  }

  /**
   * Restores the window an emitted WINDOW_UPDATE re-opened (stream 0 is the
   * connection window). Called only after the frame reached the wire, so the
   * internal window never grows ahead of what the peer was told.
   */
  def onCreditEmitted(streamId: Int, increment: Int): Unit = {
    if (increment <= 0) return
    if (streamId == 0) {
      totalConnectionCredited.addAndGet(increment.toLong)
      FlowController.refund(connectionReceiveValue, increment, FlowController.ConnectionReceiveWindow)
    } else {
      totalStreamCredited.addAndGet(increment.toLong)
      val state = streamStates.get(streamId)
      if (state.ne(null)) FlowController.refund(state.receiveWindow, increment, initialStreamWindow)
    }
  }

  /**
   * Test accessor: bytes credited to streams so far (never more than dequeued).
   */
  private[http] def totalStreamCreditedBytes: Long = totalStreamCredited.get()

  /**
   * Test accessor: bytes credited to the connection window so far (never more
   * than dequeued).
   */
  private[http] def totalConnectionCreditedBytes: Long = totalConnectionCredited.get()

  /** Test accessor: bytes that left the mux queue so far. */
  private[http] def totalDequeuedBytes: Long = totalDequeued.get()

  /** Test accessor: the connection credit pool awaiting an increment. */
  private[http] def pendingConnectionCreditBytes: Long = connectionCreditPool.get()

  /** Test accessor: the per-stream credit awaiting an increment. */
  private[http] def pendingStreamCreditBytes(streamId: Int): Long = {
    val state = streamStates.get(streamId)
    if (state.eq(null)) 0L else state.credit.get()
  }

  def consumeSendWindow(streamId: Int, bytes: Int): Unit =
    consumeSendWindow(streamId, bytes, FlowController.DefaultSendWindowTimeoutMs)

  /**
   * Bounded variant of [[consumeSendWindow]]: waits at most `timeoutMs` for
   * connection- and stream-level window, then throws
   * [[FlowController.FlowControlTimeout]] leaving both windows untouched. A
   * late WINDOW_UPDATE still resumes the waiter normally as long as the
   * deadline has not passed (no spurious timeout).
   */
  def consumeSendWindow(streamId: Int, bytes: Int, timeoutMs: Long): Unit = {
    require(bytes >= 0, "Flow-control bytes must be non-negative")
    if (bytes == 0) return

    lock.lock()
    try {
      val state    = requireStreamState(streamId)
      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.max(0L))
      while (connectionWindowValue.get() < bytes || state.window.get() < bytes) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) throw new FlowController.FlowControlTimeout(streamId, bytes, timeoutMs)
        // Await on the window that is actually short so a WINDOW_UPDATE for
        // the other level cannot wake us spuriously; the loop re-checks both.
        if (connectionWindowValue.get() < bytes) connectionUpdated.awaitNanos(remaining)
        else state.updated.awaitNanos(remaining)
        ensureStreamRegistered(streamId, state)
      }
      connectionWindowValue.addAndGet(-bytes)
      state.window.addAndGet(-bytes)
    } catch {
      case interrupted: InterruptedException =>
        Thread.currentThread().interrupt()
        throw new IllegalStateException("Interrupted while waiting for HTTP/2 flow-control window", interrupted)
    } finally lock.unlock()
  }

  def applyWindowUpdate(streamId: Int, increment: Int): Unit = {
    require(increment > 0, "WINDOW_UPDATE increment must be positive")

    lock.lock()
    try {
      if (streamId == 0) {
        val nextWindow = FlowController.checkedIncrement(connectionWindowValue.get(), increment)
        connectionWindowValue.set(nextWindow)
        connectionUpdated.signalAll()
        signalAllStreams()
      } else {
        val state      = requireStreamState(streamId)
        val nextWindow = FlowController.checkedIncrement(state.window.get(), increment)
        state.window.set(nextWindow)
        state.updated.signalAll()
      }
    } finally lock.unlock()
  }

  def registerStream(streamId: Int): Unit = {
    lock.lock()
    try {
      val previous =
        streamStates.put(streamId, new FlowController.StreamState(initialStreamWindow, lock.newCondition()))
      if (previous.ne(null)) previous.updated.signalAll()
      connectionUpdated.signalAll()
    } finally lock.unlock()
  }

  /**
   * Removes `streamId` from flow control. Received-but-uncredited bytes are
   * returned to the connection credit pool (they were charged against the
   * connection window and will never be credited at stream level, because no
   * WINDOW_UPDATE may follow a removed stream). Returns the connection-level
   * increment this true-up made due, or 0; the caller emits it.
   */
  def removeStream(streamId: Int): Int = {
    lock.lock()
    try {
      val state = streamStates.remove(streamId)
      if (state.ne(null)) {
        state.updated.signalAll()
        val uncredited = state.credit.getAndSet(0L)
        if (uncredited > 0L) connectionCreditPool.addAndGet(uncredited)
      }
      connectionUpdated.signalAll()
    } finally lock.unlock()
    takeConnectionCredit()
  }

  private def requireStreamState(streamId: Int): FlowController.StreamState = {
    val state = streamStates.get(streamId)
    if (state.eq(null)) throw new NoSuchElementException("Unknown HTTP/2 stream: " + streamId)
    state
  }

  private def ensureStreamRegistered(streamId: Int, state: FlowController.StreamState): Unit = {
    val current = streamStates.get(streamId)
    if (current.eq(null) || current.ne(state)) throw new NoSuchElementException("Unknown HTTP/2 stream: " + streamId)
  }

  private def signalAllStreams(): Unit = {
    val iterator = streamStates.values().iterator()
    while (iterator.hasNext) iterator.next().updated.signalAll()
  }
}

object FlowController {
  private val MaxWindowSize = Int.MaxValue

  /**
   * Default bound for a `consumeSendWindow` park (30s). Design choice: long
   * enough that a merely slow receiver topping up windows never trips it
   * (steady H2 transfers top up every ~16KB, i.e. milliseconds), short enough
   * that a dead peer cannot park a virtual thread — and its 16KBChunk staging —
   * forever. Distinct from a protocol violation: expiry is a local abort
   * (callers reset with CANCEL), never FLOW_CONTROL_ERROR, which is reserved
   * for actual window-overflow violations (RFC 9113 section 6.9.1).
   */
  val DefaultSendWindowTimeoutMs: Long = 30000L

  /**
   * Enforced connection receive window: 1 MiB. The RFC 9113 connection window
   * initially advertises 65535 and can only be raised with a connection-level
   * WINDOW_UPDATE; the server deliberately does not send one at setup (that
   * would add a frame to every connection and change the wire for existing
   * flows), so 1 MiB is the *tolerance* ceiling: a peer that overruns the 65535
   * it was told is still accepted up to this bound before the connection is
   * failed with FLOW_CONTROL_ERROR. Deliberately a constant, not an
   * `Http2Config` field.
   */
  val ConnectionReceiveWindow: Int = 1048576

  /**
   * Half of the advertised 64 KiB stream window: returning credit at half a
   * window keeps an upload moving without one WINDOW_UPDATE per DATA frame.
   */
  val StreamCreditThreshold: Long = 32768L

  /**
   * Half of the connection window the peer actually sees. The RFC 9113
   * connection window starts at 65535 and is never pre-announced, so crediting
   * at 524288 (half of [[ConnectionReceiveWindow]]) would deadlock: the peer
   * would exhaust 65535 and never reach the threshold. 32768 is the half-window
   * point of the peer's own view, so a compliant peer never stalls.
   */
  val ConnectionCreditThreshold: Long = 32768L

  /**
   * Wire size of a DATA frame for flow-control purposes: payload plus the pad
   * length byte (only present when padding is non-zero) plus the padding itself
   * (`FrameCodec` depads on decode, so `padLength` is 0 when the PADDED flag
   * was absent). Padding consumes window exactly like payload.
   */
  def paddedLength(data: H2Frame.Data): Int =
    data.data.length + data.padLength + (if (data.padLength > 0) 1 else 0)

  /**
   * Charge `amount` to `window`, clamping at zero. Returns true when the whole
   * amount fit (no flow-control violation).
   */
  private def charge(window: AtomicInteger, amount: Int): Boolean = {
    var charged = false
    var done    = false
    while (!done) {
      val current = window.get()
      if (current >= amount) {
        if (window.compareAndSet(current, current - amount)) {
          charged = true
          done = true
        }
      } else if (window.compareAndSet(current, 0)) done = true
    }
    charged
  }

  /** Restore `amount` to `window`, never past `max`. */
  private def refund(window: AtomicInteger, amount: Int, max: Int): Unit = {
    var done = false
    while (!done) {
      val current = window.get()
      val next    = math.min(current.toLong + amount.toLong, max.toLong).toInt
      if (window.compareAndSet(current, next)) done = true
    }
  }

  private def toIncrement(pending: Long): Int = math.min(pending, MaxWindowSize.toLong).toInt

  /**
   * Result of charging an inbound DATA frame:
   *   - `streamExceeded`: the frame went past the advertised stream window (RFC
   *     9113 6.9.1 stream error, FLOW_CONTROL_ERROR).
   *   - `connectionExceeded`: the frame went past the connection window (RFC
   *     9113 6.9.1 connection error, GOAWAY(FLOW_CONTROL_ERROR)).
   */
  final case class ReceiveOutcome(streamExceeded: Boolean, connectionExceeded: Boolean)

  object ReceiveOutcome {
    val Allowed: ReceiveOutcome = ReceiveOutcome(streamExceeded = false, connectionExceeded = false)
  }

  private def checkedIncrement(window: Int, increment: Int): Int = {
    val nextWindow = window.toLong + increment.toLong
    if (nextWindow > MaxWindowSize.toLong) throw new FlowControlException("HTTP/2 flow-control window exceeded 2^31-1")
    nextWindow.toInt
  }

  private def requireValidInitialWindow(window: Int, name: String): Unit =
    require(window >= 0 && window <= MaxWindowSize, "Initial " + name + " window must be in [0, 2^31-1]")

  final class FlowControlException(message: String)
      extends IllegalStateException(message + " (" + H2Error.Code.FLOW_CONTROL_ERROR.value + ")")

  /**
   * A `consumeSendWindow` park outlived its bound with no WINDOW_UPDATE and no
   * `removeStream`. Local abort signal, not a peer protocol violation: the send
   * path maps it to RST_STREAM(CANCEL), reusing the single T5 RST send site.
   */
  final class FlowControlTimeout(streamId: Int, bytes: Int, timeoutMs: Long)
      extends IllegalStateException(
        s"Timed out after ${timeoutMs}ms waiting for $bytes flow-control window bytes on stream $streamId",
      ) {
    override def fillInStackTrace(): Throwable = this
  }

  private final class StreamState(initialWindow: Int, val updated: Condition) {
    val window: AtomicInteger        = new AtomicInteger(initialWindow)
    val receiveWindow: AtomicInteger = new AtomicInteger(initialWindow)
    val credit: AtomicLong           = new AtomicLong(0L)
  }
}
