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

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong}
import java.util.concurrent.locks.{Condition, ReentrantLock}
import java.util.concurrent.TimeUnit

/**
 * Tracks HTTP/2 flow-control windows (RFC 9113 section 6.9): one
 * connection-level window plus one per-stream window, in both directions.
 *
 * Send side: `consumeSendWindow` parks the calling Loom virtual thread on a
 * Condition under backpressure (no spin, no ZIO fiber involved). The park is
 * always bounded (see `DefaultSendWindowTimeoutMs`) and also wakes on
 * WINDOW_UPDATE, stream reset/cancellation ([[cancelStream]] /
 * [[removeStream]]) and connection-level updates, so a dead or reset peer
 * cannot park a virtual thread forever. On expiry the waiter gets a
 * [[FlowController.FlowControlTimeout]] and the caller is expected to reset the
 * stream; windows are untouched. A reset stream wakes with
 * [[FlowController.StreamCancelled]] and the sender aborts quietly without
 * echoing an RST.
 *
 * Receive side: the connection window
 * ([[FlowController.ConnectionReceiveWindow]]) and each stream's advertised
 * `INITIAL_WINDOW_SIZE` are charged on arrival ([[onDataReceived]]). Connection
 * credit is returned as frames are queued (for streamed and marked-buffered
 * streams) or dequeued/dropped; per-stream credit is returned only when the
 * buffered body is dequeued or the streaming handler pulls the frame, so a slow
 * streaming consumer stalls only its own stream. Credit is only handed out once
 * half a window has been consumed; the emitted increment restores the internal
 * window ([[onCreditEmitted]]), so the window never runs ahead of what the peer
 * was told. Windows are never allowed to go negative: an overrun clamps to zero
 * and is reported to the caller, which resets the stream or fails the
 * connection.
 *
 * jvm-perf notes: the wait stays a Condition park (no spinning); lengths and
 * deadlines are primitive `long`/`int` (no boxing); the hot consume/charge
 * paths make no megamorphic calls; `ReceiveOutcome.Allowed` is a shared
 * singleton, so the common "frame fits" path allocates nothing; per-stream
 * state lives in an [[H2IntTable]] probed by primitive stream id, so a frame's
 * window lookup allocates nothing and boxes no key.
 *
 * Threading: the per-stream table is a plain (non-thread-safe) structure. Every
 * access - including the [[streamWindow]] read - is serialized by `lock`, the
 * `ReentrantLock` that already guarded every mutation of the previous
 * `ConcurrentHashMap`. `consumeSendWindow` holds it across the bounded
 * `Condition.awaitNanos` park (which releases it while parked), exactly as
 * before; no code path touches the table outside that lock.
 */
final class FlowController(initialConnectionWindow: Int, initialStreamWindow: Int) {
  FlowController.requireValidInitialWindow(initialConnectionWindow, "connection")
  FlowController.requireValidInitialWindow(initialStreamWindow, "stream")

  private val lock                                           = new ReentrantLock(true)
  private val connectionUpdated                              = lock.newCondition()
  private val connectionWindowValue                          = new AtomicInteger(initialConnectionWindow)
  private val streamStates                                   = new H2IntTable[FlowController.StreamState]()
  // Peer's SETTINGS_INITIAL_WINDOW_SIZE for the *send* direction. RFC 9113
  // starts it at 65535 and changes it only through the peer's SETTINGS; it is
  // not the same knob as the receive window this server advertises.
  // Configured send-window cap: the window streams start with, and the upper
  // bound for a peer's SETTINGS_INITIAL_WINDOW_SIZE (a larger advertised value
  // does not widen the sender past this; a smaller one narrows it).
  private val configuredSendWindow: Int                      = initialStreamWindow
  @volatile private var sendInitialWindow: Int               = initialStreamWindow
  // True once the peer explicitly advertised SETTINGS_INITIAL_WINDOW_SIZE;
  // the sender slices frames to it only then, preserving the configured-window
  // stall behaviour when the peer leaves the setting out.
  @volatile private var peerInitialWindowAdvertised: Boolean = false
  private val connectionReceiveValue                         = new AtomicInteger(FlowController.ConnectionReceiveWindow)
  private val connectionCreditPool                           = new AtomicLong(0L)
  private val totalDequeued                                  = new AtomicLong(0L)
  private val totalStreamCredited                            = new AtomicLong(0L)
  private val totalConnectionCredited                        = new AtomicLong(0L)
  // Set once the owning connection is torn down: parked and future senders
  // fail fast instead of parking to their deadline (see invalidate).
  private val invalidated                                    = new AtomicBoolean(false)

  /**
   * Per-stream credit threshold actually used by this controller: half a
   * window, but never more than the window the peer can spend. A fixed
   * half-of-64-KiB threshold would never be reached when `initialWindowSize` is
   * configured below it, so the receiver would hold a permanently zero window:
   * a stall, not a bound. Default 65535 advertises the documented 32768.
   */
  private val streamCreditThreshold: Long =
    math.max(1L, math.min(FlowController.StreamCreditThreshold, initialStreamWindow.toLong))

  def connectionWindow: Int = connectionWindowValue.get()

  /** Remaining connection *receive* window, in bytes. */
  def connectionReceiveWindow: Int = connectionReceiveValue.get()

  def streamWindow(streamId: Int): Int = {
    lock.lock()
    try requireStreamState(streamId).window.get()
    finally lock.unlock()
  }

  /** Remaining *receive* window of `streamId`, in bytes. */
  def streamReceiveWindow(streamId: Int): Int = {
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.eq(null)) throw new NoSuchElementException("Unknown HTTP/2 stream: " + streamId)
      state.receiveWindow.get()
    } finally lock.unlock()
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
    lock.lock()
    try {
      val connectionOk = FlowController.charge(connectionReceiveValue, paddedLength)
      val state        = streamStates.get(streamId)
      val streamOk     = if (state.eq(null)) true else FlowController.charge(state.receiveWindow, paddedLength)
      if (connectionOk && streamOk) FlowController.ReceiveOutcome.Allowed
      else new FlowController.ReceiveOutcome(streamExceeded = !streamOk, connectionExceeded = !connectionOk)
    } finally lock.unlock()
  }

  /**
   * Records inbound DATA that has left the mux queue and is being consumed by a
   * buffered/prefetch body assembler. For a stream marked buffered, the
   * connection-level credit was already settled at queue/mark time, so only the
   * per-stream credit is added here. A removed stream (`state == null`) adds
   * nothing: teardown already settled its connection credit.
   */
  def onDataDequeued(streamId: Int, paddedLength: Int): Unit = {
    if (paddedLength <= 0) return
    totalDequeued.addAndGet(paddedLength.toLong)
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.ne(null)) {
        if (!state.buffered.get()) connectionCreditPool.addAndGet(paddedLength.toLong)
        state.credit.addAndGet(paddedLength.toLong)
      }
    } finally lock.unlock()
  }

  // ---------------------------------------------------------------- streaming
  // A streamed request body is consumer-paced on purpose: the per-stream
  // receive window is only credited when the handler pulls a frame, so a slow
  // consumer stops the peer at its advertised window instead of growing the
  // inbound queue. The *connection* window is not consumer-paced, because one
  // slow stream must never starve its siblings: it is credited when the frame
  // is queued for an already-marked streaming stream. Frames queued before the
  // mark are tracked in `uncredited` and moved to the connection pool when the
  // cursor first pulls (or when the stream is released), so every byte is
  // credited exactly once.

  /**
   * Marks `streamId` as consumer-paced. Idempotent; a stream that is already
   * gone is simply not marked.
   */
  private[h2] def markStreaming(streamId: Int): Unit = {
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.ne(null)) state.streaming.set(true)
    } finally lock.unlock()
  }

  /**
   * Declares `streamId` non-streaming (prefetch/read-before-dispatch): its
   * connection-level credit is settled immediately for every frame already
   * queued, and subsequent queued frames are credited immediately on arrival.
   * Per-stream credit is still granted at [[onDataDequeued]].
   *
   * Must be called before the transport dequeues body frames so no frame can be
   * both settled here and credited again by [[onDataDequeued]].
   */
  private[h2] def markBuffered(streamId: Int): Unit = {
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.ne(null)) {
        state.buffered.set(true)
        val pending = state.uncredited.getAndSet(0L)
        if (pending > 0L) connectionCreditPool.addAndGet(pending)
      }
    } finally lock.unlock()
  }

  /**
   * Atomically classifies one DATA frame that reached a stream's queue for
   * connection-credit accounting: an already-streaming or already-marked
   * buffered stream is credited to the connection pool now (returns `true`). A
   * stream whose delivery mode is still undecided records the bytes as
   * uncredited for later claim/mark/teardown, or, if the stream has already
   * been removed, credits the connection pool immediately so the bytes are
   * never dropped by a publication/teardown race.
   */
  private[h2] def onStreamingDelivery(streamId: Int, paddedLength: Int): Boolean = {
    if (paddedLength <= 0) return false
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.eq(null) || state.streaming.get() || state.buffered.get()) {
        connectionCreditPool.addAndGet(paddedLength.toLong)
        true
      } else {
        state.uncredited.addAndGet(paddedLength.toLong)
        false
      }
    } finally lock.unlock()
  }

  /**
   * Moves every byte queued before the streaming mark into the connection
   * credit pool. Called when the cursor is created (the mark is already set)
   * and again on each pull, so a frame that raced the mark is not missed.
   */
  private[h2] def claimStreamingConnectionCredit(streamId: Int): Unit = {
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.ne(null)) {
        val pending = state.uncredited.getAndSet(0L)
        if (pending > 0L) connectionCreditPool.addAndGet(pending)
      }
    } finally lock.unlock()
  }

  /**
   * Records one frame the streaming consumer pulled from the mux queue. The
   * stream-level credit becomes due here - this is the demand signal - while
   * connection credit was already granted at queuing time. `allowStreamCredit`
   * is false for the terminal frame: no per-stream WINDOW_UPDATE may follow the
   * peer's END_STREAM.
   */
  private[h2] def onStreamingDataPulled(streamId: Int, paddedLength: Int, allowStreamCredit: Boolean): Unit = {
    if (paddedLength <= 0) return
    totalDequeued.addAndGet(paddedLength.toLong)
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.ne(null)) {
        val pending = state.uncredited.getAndSet(0L)
        if (pending > 0L) connectionCreditPool.addAndGet(pending)
        if (allowStreamCredit) state.credit.addAndGet(paddedLength.toLong)
      }
    } finally lock.unlock()
  }

  /**
   * DATA that was rejected at the stream level (a frame past the stream's
   * receive window). The frame is charged to both windows by [[onDataReceived]]
   * before the verdict, so the connection-level bytes are already spent; this
   * true-up records them as consumed and puts them in the connection credit
   * pool. Without it every stream-level RST leaks connection window credit
   * until an unrelated frame trips `connectionExceeded`/GOAWAY.
   */
  def onRejectedData(paddedLength: Int): Unit = {
    if (paddedLength <= 0) return
    totalDequeued.addAndGet(paddedLength.toLong)
    connectionCreditPool.addAndGet(paddedLength.toLong)
  }

  /**
   * DATA that was drained instead of delivered (the stream was reset or already
   * closed). Only the connection window applies; the bytes are consumed by the
   * drain, so they are credited back to the connection pool immediately.
   * Returns the charge verdict: a non-compliant peer can still overrun the
   * connection window with DATA for a stream that no longer exists, and that
   * must fail the connection (RFC 9113 section 6.9.1).
   */
  def onOrphanDataReceived(paddedLength: Int): FlowController.ReceiveOutcome = {
    if (paddedLength <= 0) return FlowController.ReceiveOutcome.Allowed
    val connectionOk = FlowController.charge(connectionReceiveValue, paddedLength)
    totalDequeued.addAndGet(paddedLength.toLong)
    if (connectionOk) connectionCreditPool.addAndGet(paddedLength.toLong)
    new FlowController.ReceiveOutcome(streamExceeded = false, connectionExceeded = !connectionOk)
  }

  /**
   * Claims (and returns) the per-stream WINDOW_UPDATE increment owed once at
   * least half the advertised receive window has been consumed, or 0.
   *
   * The increment is restored to the enforced window **here**, i.e. before the
   * caller writes the frame, and not after it. A peer may spend the credit the
   * instant it reads the WINDOW_UPDATE, on a different thread than the one that
   * wrote it; refunding after the write lets that DATA frame be charged against
   * a window that is still zero, which shows up as a spurious
   * `FLOW_CONTROL_ERROR` (and, with a small advertised window, does so
   * reliably). The window therefore never lags the peer's view; a failed write
   * leaves the local window slightly more tolerant than the peer's, which is
   * safe: a peer cannot send against credit it was never told about.
   *
   * Per-stream bytes and connection-pool bytes are credited independently for
   * the same frames (see [[onStreamingDataPulled]] and [[markBuffered]]), so a
   * stream-level increment never changes the connection's pending credit.
   */
  def takeStreamCredit(streamId: Int): Int = {
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.eq(null)) 0
      else {
        var result = 0
        var done   = false
        while (!done) {
          val pending = state.credit.get()
          if (pending < streamCreditThreshold) {
            result = 0
            done = true
          } else if (state.credit.compareAndSet(pending, 0L)) {
            result = FlowController.toIncrement(pending)
            FlowController.refund(state.receiveWindow, result, initialStreamWindow)
            done = true
          }
        }
        result
      }
    } finally lock.unlock()
  }

  /**
   * Marks `streamId` cancelled and wakes a sender parked in
   * [[consumeSendWindow]]. Called by the local reset path and on peer
   * RST_STREAM so the parked response writer aborts quietly instead of waiting
   * out the send-window timeout or emitting a second RST.
   */
  private[h2] def cancelStream(streamId: Int): Unit = {
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.ne(null)) {
        state.cancelled.set(true)
        state.updated.signalAll()
      }
    } finally lock.unlock()
  }

  /**
   * Claims (and returns) the connection WINDOW_UPDATE increment owed once half
   * the window the peer actually sees has been consumed, or 0. Like
   * [[takeStreamCredit]], the increment is restored to the enforced connection
   * window before the frame is written, so a peer that spends the credit
   * immediately is never charged against a stale zero window.
   */
  def takeConnectionCredit(): Int = {
    var result = 0
    var done   = false
    while (!done) {
      val pending = connectionCreditPool.get()
      if (pending < FlowController.ConnectionCreditThreshold) done = true
      else if (connectionCreditPool.compareAndSet(pending, 0L)) {
        val increment = FlowController.toIncrement(pending)
        FlowController.refund(connectionReceiveValue, increment, FlowController.ConnectionReceiveWindow)
        result = increment
        done = true
      }
    }
    result
  }

  /**
   * Records that a claimed increment reached the wire. The window itself was
   * already restored by [[takeStreamCredit]] / [[takeConnectionCredit]]; this
   * only maintains the credited-byte totals the suites assert against.
   */
  def onCreditEmitted(streamId: Int, increment: Int): Unit = {
    if (increment <= 0) return
    if (streamId == 0) totalConnectionCredited.addAndGet(increment.toLong)
    else totalStreamCredited.addAndGet(increment.toLong)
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
    lock.lock()
    try {
      val state = streamStates.get(streamId)
      if (state.eq(null)) 0L else state.credit.get()
    } finally lock.unlock()
  }

  def consumeSendWindow(streamId: Int, bytes: Int): Unit =
    consumeSendWindow(streamId, bytes, FlowController.DefaultSendWindowTimeoutMs)

  /**
   * Bounded variant of [[consumeSendWindow]]: waits at most `timeoutMs` for
   * connection- and stream-level window, then throws
   * [[FlowController.FlowControlTimeout]] leaving both windows untouched. A
   * late WINDOW_UPDATE still resumes the waiter normally as long as the
   * deadline has not passed (no spurious timeout). A stream reset while parked
   * wakes with [[FlowController.StreamCancelled]] instead.
   */
  def consumeSendWindow(streamId: Int, bytes: Int, timeoutMs: Long): Unit = {
    require(bytes >= 0, "Flow-control bytes must be non-negative")
    if (bytes == 0) return

    lock.lock()
    try {
      val state    = requireStreamState(streamId)
      if (invalidated.get())
        throw new IllegalStateException("HTTP/2 connection closed while waiting for flow-control window")
      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.max(0L))
      while (connectionWindowValue.get() < bytes || state.window.get() < bytes) {
        if (state.cancelled.get()) throw new FlowController.StreamCancelled(streamId)
        if (invalidated.get())
          throw new IllegalStateException("HTTP/2 connection closed while waiting for flow-control window")
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) throw new FlowController.FlowControlTimeout(streamId, bytes, timeoutMs)
        // Await on the window that is actually short so a WINDOW_UPDATE for
        // the other level cannot wake us spuriously; the loop re-checks both.
        if (connectionWindowValue.get() < bytes) connectionUpdated.awaitNanos(remaining)
        else state.updated.awaitNanos(remaining)
        if (state.cancelled.get()) throw new FlowController.StreamCancelled(streamId)
        if (invalidated.get())
          throw new IllegalStateException("HTTP/2 connection closed while waiting for flow-control window")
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

  /** The peer's current SETTINGS_INITIAL_WINDOW_SIZE for streams we send on. */
  def sendInitialWindowSize: Int = sendInitialWindow

  /** The configured send-window cap (also the initial value). */
  def configuredSendInitialWindow: Int = configuredSendWindow

  /**
   * True when the peer's SETTINGS_INITIAL_WINDOW_SIZE narrowed the send window
   * below the configured cap; the response sender slices DATA frames to it so a
   * small advertised window still makes progress.
   */
  def peerAdvertisedInitialWindow: Boolean = sendInitialWindow < configuredSendWindow

  /**
   * Applies the peer's SETTINGS_INITIAL_WINDOW_SIZE (RFC 9113 section 6.5.2):
   * every open stream's send window is adjusted by the delta (which may make it
   * negative - the sender parks until a WINDOW_UPDATE brings it positive), and
   * streams opened later start at `newWindow`. A negative value or an adjusted
   * window above 2^31-1 is a connection error, reported as
   * [[FlowController.FlowControlException]]; windows are left untouched on
   * failure.
   */
  def applyInitialWindowSize(newWindow: Int): Unit = {
    if (newWindow < 0)
      throw new FlowController.FlowControlException("HTTP/2 SETTINGS_INITIAL_WINDOW_SIZE must be non-negative")
    lock.lock()
    try {
      val delta = newWindow.toLong - sendInitialWindow.toLong
      if (delta != 0L) {
        var overflow = false
        streamStates.foreach { (_, state) =>
          if (!overflow && state.window.get().toLong + delta > FlowController.MaxWindowSize.toLong) overflow = true
        }
        if (overflow)
          throw new FlowController.FlowControlException("HTTP/2 flow-control window exceeded 2^31-1")
        sendInitialWindow = newWindow
        streamStates.foreach { (_, state) =>
          val next = state.window.get().toLong + delta
          state.window.set(math.max(Int.MinValue.toLong, next).toInt)
          state.updated.signalAll()
        }
      }
    } finally lock.unlock()
  }

  def registerStream(streamId: Int): Unit = {
    lock.lock()
    try {
      val previous =
        streamStates.put(streamId, new FlowController.StreamState(sendInitialWindow, lock.newCondition()))
      if (previous.ne(null)) previous.updated.signalAll()
      connectionUpdated.signalAll()
    } finally lock.unlock()
  }

  /**
   * Removes `streamId` from flow control and wakes any sender parked in
   * [[consumeSendWindow]] with [[StreamCancelled]]. No per-stream WINDOW_UPDATE
   * may follow a removed stream: its remaining per-stream credit is discarded,
   * while bytes queued before the delivery mode was decided are moved into the
   * connection credit pool here so nothing leaks. Returns the connection-level
   * increment this true-up made due, or 0; the caller emits it.
   */
  def removeStream(streamId: Int): Int = {
    lock.lock()
    try {
      val state = streamStates.remove(streamId)
      if (state.ne(null)) {
        state.cancelled.set(true)
        state.credit.set(0L)
        state.updated.signalAll()
        // Any bytes queued before the delivery mode was decided (or before the
        // streaming cursor claimed them) were never connection-credited; the
        // stream is going away, so credit them now instead of leaking them.
        val uncredited = state.uncredited.getAndSet(0L)
        if (uncredited > 0L) connectionCreditPool.addAndGet(uncredited)
      }
      connectionUpdated.signalAll()
    } finally lock.unlock()
    takeConnectionCredit()
  }

  /**
   * Wake every parked sender without changing any window (drain signal): the
   * waiter re-checks its predicates and re-parks when the window is still
   * short, so in-flight work is never aborted — it just observes the drain
   * promptly instead of sleeping to its deadline. See [[invalidate]] for the
   * force-release twin used on connection teardown.
   */
  def wakeAll(): Unit = {
    lock.lock()
    try {
      connectionUpdated.signalAll()
      signalAllStreams()
    } finally lock.unlock()
  }

  /**
   * Tear the connection down for flow-control purposes: every thread parked in
   * [[consumeSendWindow]] is woken and fails fast with `IllegalStateException`,
   * and future sends fail the same way, instead of parking to their deadline
   * against a dead connection. Idempotent.
   */
  def invalidate(): Unit = {
    invalidated.set(true)
    wakeAll()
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

  private def signalAllStreams(): Unit =
    streamStates.foreach((_, state) => state.updated.signalAll())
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
   * length byte (when PADDED is set, even for pad length zero) plus the padding
   * itself (`padLength == -1` marks unpadded; `FrameCodec` depads on decode).
   * Padding consumes window exactly like payload.
   */
  def paddedLength(data: H2Frame.Data): Int =
    if (data.padLength < 0) data.data.length
    else data.data.length + 1 + data.padLength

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
   * reset. Local abort signal, not a peer protocol violation: the send path
   * maps it to RST_STREAM(CANCEL), reusing the single shared RST send site.
   */
  final class FlowControlTimeout(streamId: Int, bytes: Int, timeoutMs: Long)
      extends IllegalStateException(
        s"Timed out after ${timeoutMs}ms waiting for $bytes flow-control window bytes on stream $streamId",
      ) {
    override def fillInStackTrace(): Throwable = this
  }

  /** A reset/closed stream woke a parked sender; no RST echo is owed. */
  final class StreamCancelled(streamId: Int)
      extends IllegalStateException(s"HTTP/2 stream $streamId was reset while waiting for the send window") {
    override def fillInStackTrace(): Throwable = this
  }

  private final class StreamState(initialWindow: Int, val updated: Condition) {
    val window: AtomicInteger        = new AtomicInteger(initialWindow)
    val receiveWindow: AtomicInteger = new AtomicInteger(initialWindow)
    val credit: AtomicLong           = new AtomicLong(0L)

    /** Consumer-paced receive credit (see [[markStreaming]]). */
    val streaming: AtomicBoolean = new AtomicBoolean(false)

    /** Prefetch/read-before-dispatch mode: connection credit at queue time. */
    val buffered: AtomicBoolean = new AtomicBoolean(false)

    /** Set on reset so a parked sender wakes and aborts without an RST echo. */
    val cancelled: AtomicBoolean = new AtomicBoolean(false)

    /**
     * DATA queued before the delivery mode was decided, awaiting connection
     * credit.
     */
    val uncredited: AtomicLong = new AtomicLong(0L)
  }
}
