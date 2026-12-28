package zio.http.h2

import java.io.{EOFException, IOException, InputStream, OutputStream}
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.mux.{Mux, MuxError, MuxStream}

import zio.http.Http2Config
import zio.http.h2.hpack.{HeaderField, HpackCodec}
import zio.http.stream.{H2State, Out, Phase, Transition}

final class H2Connection(
  input: InputStream,
  output: OutputStream,
  maxConcurrentStreams: Int = 100,
  flowController: FlowController =
    new FlowController(H2Settings.DefaultInitialWindowSize.toInt, H2Settings.DefaultInitialWindowSize.toInt),
  hpackCodec: HpackCodec = new HpackCodec(),
  localSettings: Option[List[Setting]] = None,
  maxHeaderListSize: Int = 8192,
  idleTimeoutMs: Long = 60000,
  requestTimeoutMs: Long = 30000,
  drainTimeoutMs: Long = 1000,
  // Header-fragment (CONTINUATION) completion deadline for an incomplete
  // header block. Expiry resets the stream with RST_STREAM(CANCEL).
  // Non-positive disables. Forwarded from Connector.headerTimeoutMs.
  // Appended last (never inserted mid-list) so existing positional call
  // sites cannot silently rebind.
  headerTimeoutMs: Long = 5000,
  /**
   * Initial per-connection read buffer size; grows on demand for large frames.
   */
  readBufferSize: Int = 1024,
) {
  require(readBufferSize > 0, s"readBufferSize must be positive: $readBufferSize")
  import H2Connection._
  import H2Frame._

  private val mux                                         = Mux[Int, H2Frame, H2Frame](maxConcurrentStreams)
  private val effectiveLocalSettings: List[Setting]       = localSettings.getOrElse(
    H2Connection.settingsFor(
      maxConcurrentStreams,
      H2Settings.DefaultInitialWindowSize.toInt,
      H2Settings.DefaultMaxFrameSize.toInt,
      None,
    ),
  )
  private val closed                                      = new AtomicBoolean(false)
  // Set by the first graceful drain: exactly one GOAWAY goes out per
  // connection and a watcher closes the connection once streams/handlers drain.
  private val draining                                    = new AtomicBoolean(false)
  private val drainWatcherStarted                         = new AtomicBoolean(false)
  private val activeStreams                               = new H2IntTable[MuxStream[Int, H2Frame, H2Frame]]()
  // Stream ids reset by either side, remembered for RFC 9113 section 5.1
  // frame tolerance: trailing HEADERS/DATA on such a stream are dropped
  // instead of being mistaken for a new or malformed stream. Bounded by
  // pruning old ids as the monotonic stream id advances.
  private val resetStreams                                = new ConcurrentHashMap[Int, java.lang.Boolean]()
  // Client-initiated stream ids actually opened or consumed (rejects/refusals
  // included), so frames on never-opened, skipped, or wrong-parity ids below
  // highestStreamId remain connection protocol errors.
  private val openedStreams                               = new ConcurrentHashMap[Int, java.lang.Boolean]()
  // Per-stream derived lifecycle (RFC 9113 5.1 phases), one entry per entry in
  // `activeStreams`: registered when the stream opens and removed wherever the
  // stream is forgotten. The machine never decides wire output here - the
  // connection keeps every protocol authority - it supplies the stream's
  // derived phase (initial-vs-trailer HEADERS, peer END_STREAM, local end).
  private val streamLifecycles                            = new ConcurrentHashMap[Int, H2StreamLifecycle]()
  private val activeHandlers                              = ConcurrentHashMap.newKeySet[Thread]()
  private val decodedRequestHeaders                       = new ConcurrentHashMap[Int, List[HeaderField]]()
  private val writeLock                                   = new Object
  private var readBuffer: Chunk[Byte]                     = Chunk.empty
  private val maxReadBufferSize                           = H2Settings.DefaultMaxFrameSize.toInt + 9
  private var readScratch: Array[Byte]                    = new Array[Byte](readBufferSize)
  private var peerSettings: List[Setting]                 = Nil
  private var pendingHeaders: PendingHeaders              = null
  @volatile private var pendingTimer: ScheduledFuture[?]  = null
  // Stream whose partial header block was discarded by the flood cap or the
  // header-timeout expiry (RST CANCEL already sent): trailing in-flight
  // CONTINUATIONs for it are ignored per RFC 9113 section 5.1 tolerance so
  // the connection survives. Cleared when a new header block starts. 0 = none
  // (0 is never a valid stream id).
  @volatile private var resetPendingStreamId: Int         = 0
  @volatile private var settingsAcknowledged              = false
  @volatile private var highestStreamId                   = 0
  @volatile private var lastGoAwayStreamId                = Int.MaxValue
  // Package-private test seam invoked inside the admission gate after the
  // going-away check and before a new stream opens; lets concurrency tests
  // deterministically pause stream admission against a graceful drain.
  @volatile private[h2] var streamAdmissionHook: Runnable = null

  /**
   * Live control plane for this connection (T5): shares this connection's
   * `writeLock` (one writer lock per OutputStream), the mux, and reports the
   * real highest stream id on idle GOAWAY. All of its blocking waits run on
   * Loom virtual threads, never ZIO fibers.
   */
  private val control: H2ConnectionControl =
    new H2ConnectionControl(
      output,
      mux,
      idleTimeoutMs = idleTimeoutMs,
      requestTimeoutMs = requestTimeoutMs,
      writeLock = writeLock,
      lastStreamId = () => highestStreamId,
      drainTimeoutMs = drainTimeoutMs,
      onGracefulShutdown = () => initiateGracefulShutdown(),
      timerResetHandler = (streamId, errorCode) => sendReset(streamId, errorCode),
    )

  def getWriteLock: Object = writeLock

  /*
   * Guards `activeStreams` only. The table is a plain open-addressed array (no
   * locks, no volatile slots), but its contents are genuinely shared:
   *   - the reader thread opens streams and forgets them on RST/WINDOW_UPDATE
   *     overflow/GOAWAY bookkeeping,
   *   - every per-stream handler virtual thread forgets its own stream when it
   *     closes the stream or exits,
   *   - the control timer virtual thread forgets a stream whose header-fragment
   *     deadline expires, and the idle-timer thread polls emptiness for the
   *     GOAWAY drain.
   * So it is NOT single-threaded, and this monitor is the minimal
   * synchronization: it is held for one array probe (no I/O, no callbacks, no
   * HPACK, no waits) and is deliberately separate from `writeLock`, which is
   * held across blocking socket writes - sharing it would let a slow client
   * stall the reader thread behind a write. Lock order is one-way:
   * `writeLock` may be held when this monitor is taken (`markLocalFrameWrite`),
   * never the reverse.
   */
  private val streamsLock = new Object

  private def registerActiveStream(streamId: Int, stream: MuxStream[Int, H2Frame, H2Frame]): Unit =
    streamsLock.synchronized {
      activeStreams.put(streamId, stream)
      ()
    }

  private def forgetActiveStream(streamId: Int): Unit =
    streamsLock.synchronized {
      activeStreams.remove(streamId)
      ()
    }

  private def hasActiveStreams: Boolean = streamsLock.synchronized(activeStreams.isEmpty)

  def connectionControl: H2ConnectionControl = control

  def currentHighestStreamId: Int = highestStreamId

  /**
   * Returns the request header fields for `streamId`, HPACK-decoded by the
   * single-threaded reader in wire-arrival order.
   *
   * RFC 7541 section 2.3.2 requires header blocks to be decoded in the exact
   * order the peer's encoder produced them, because each block can reference
   * dynamic-table entries established by earlier blocks. Decoding on the
   * per-stream handler threads instead lets blocks be decoded out of wire order
   * (handler threads are scheduled arbitrarily), which desyncs the shared
   * decoder's dynamic table and mis-resolves indexed headers across concurrent
   * streams. Decoding here, on the reader thread, keeps decode order == wire
   * order by construction.
   */
  def takeDecodedRequestHeaders(streamId: Int): List[HeaderField] =
    decodedRequestHeaders.remove(streamId)

  /**
   * True once the peer's END_STREAM has been observed for `streamId` (even if
   * the handler has not pulled the queued frames yet). Used to stop the body
   * completion deadline once the peer side is complete.
   */
  private[h2] def peerEnded(streamId: Int): Boolean = {
    val lifecycle = streamLifecycles.get(streamId)
    lifecycle != null && lifecycle.remoteEnded
  }

  /**
   * Writes a response HEADERS frame directly to the wire, bypassing the
   * per-stream outbound queue and the writer thread.
   *
   * The response HEADERS frame is the only frame type whose bytes depend on the
   * shared per-connection HPACK encoder state (RFC 7541 section 2.3.2 requires
   * the receiver to process header blocks in the exact order the sender's
   * encoder mutated its dynamic table). Draining streams in per-stream table
   * order is unrelated to enqueue order, so routing HEADERS through the queue
   * lets the wire-write order diverge from the encode order and corrupts the
   * peer's dynamic table.
   *
   * `buildFrame` is evaluated inside `writeLock`, so the HPACK encode and the
   * wire write happen atomically on the same thread under the same lock: the
   * wire-write order is the encode order by construction. The same
   * local-frame-write bookkeeping the writer thread would have applied
   * (half-close on END_STREAM, `activeStreams` cleanup) is replicated here so
   * the direct-write path keeps stream lifecycle tracking correct.
   */
  def writeHeadersDirect(stream: MuxStream[Int, H2Frame, H2Frame], buildFrame: => H2Frame.Headers): Unit =
    writeLock.synchronized {
      if (stream.isClosed) throw new H2Connection.StreamClosed
      val frame = buildFrame
      output.write(FrameCodec.encode(frame).toArray)
      output.flush()
      markLocalFrameWrite(stream, frame)
    }

  /**
   * RFC 9113 section 6.8 graceful drain: emit GOAWAY(NO_ERROR) carrying the
   * real highest processed stream id, refuse subsequently-opened streams with
   * REFUSED_STREAM, wake parked flow-control senders, and close the connection
   * once no streams or handler threads remain. In-flight streams keep running
   * to completion; [[closeNow]] force-releases survivors. Idempotent.
   */
  def drain(): Unit = {
    if (draining.compareAndSet(false, true)) {
      control.claimGoAwayOnce(highestStreamId).foreach { lastStreamId =>
        try control.writeGoAwayClaimed(lastStreamId, H2Error.Code.NO_ERROR)
        catch { case NonFatal(_) => () }
      }
      flowController.wakeAll()
      startDrainWatcher()
    }
  }

  /**
   * Force-close: fail fast every thread parked in a flow-control wait (via
   * [[FlowController.invalidate]]) and tear the connection down, closing the
   * streams so parked frame readers observe the teardown. Idempotent.
   */
  def closeNow(): Unit = {
    flowController.invalidate()
    shutdown(connectionCancelled("closed"))
  }

  private def startDrainWatcher(): Unit =
    if (drainWatcherStarted.compareAndSet(false, true)) {
      Thread
        .ofVirtual()
        .name("zio-http-h2-drain-watcher")
        .start(runnable {
          var interrupted = false
          var running     = true
          while (running && !closed.get() && !isDrainQuiescent) {
            try Thread.sleep(1L)
            catch {
              case _: InterruptedException =>
                interrupted = true
                Thread.currentThread().interrupt()
                running = false
            }
          }
          if (!interrupted && draining.get() && !closed.get())
            shutdown(connectionCancelled("drained"))
        })
    }

  private def isDrainQuiescent: Boolean =
    streamsLock.synchronized(activeStreams.isEmpty) && activeHandlers.isEmpty

  /**
   * Writes a response DATA frame directly under the connection write lock,
   * serialized with HEADERS/control writes. This replaces the per-connection
   * writer virtual thread for DATA: the calling handler runs on its own
   * per-stream VT, and a blocking socket write there provides natural
   * backpressure instead of a queue + poller.
   */
  def writeDataFrame(stream: MuxStream[Int, H2Frame, H2Frame], frame: H2Frame.Data): Unit =
    writeLock.synchronized {
      // Unlike DATA-before-HEADERS, a reset that wins the lock after the
      // sender passed its pre-send check must not be followed by DATA.
      if (stream.isClosed) throw new H2Connection.StreamClosed
      output.write(FrameCodec.encode(frame).toArray)
      output.flush()
      markLocalFrameWrite(stream, frame)
    }

  /**
   * Writes a WINDOW_UPDATE frame under the connection write lock (`streamId` 0
   * is the connection-level window). Returns true when the frame reached the
   * wire, false when the increment was non-positive or a phase guard suppressed
   * it.
   *
   * Phase gate: no WINDOW_UPDATE is written once the connection is draining
   * (GOAWAY sent), closed, or after an inbound GOAWAY (which sets `closed`),
   * and no stream-level WINDOW_UPDATE is written for a stream that is gone,
   * closed, or half-closed - a stream's receive side ends with its END_STREAM,
   * so crediting it afterwards would be a WINDOW_UPDATE for a closed stream on
   * the peer's side.
   *
   * The window itself is restored by `FlowController.takeStreamCredit` /
   * `takeConnectionCredit` before the write; this method reports whether the
   * frame reached the wire so the caller can update the credited-byte totals
   * via `FlowController.onCreditEmitted`.
   */
  def writeWindowUpdate(streamId: Int, increment: Int): Boolean = {
    val (streamWritten, _) = writeWindowUpdates(streamId, increment, connectionIncrement = 0)
    streamWritten
  }

  /**
   * Writes the per-stream and connection credit owed by **one dequeue batch**
   * under a single lock acquisition and a single flush. Returns which of the
   * two frames reached the wire (`streamWritten`, `connectionWritten`).
   *
   * This is the batch shape of [[writeWindowUpdate]]: a read loop that drains
   * several DATA frames computes one increment per level and emits both credit
   * frames together, so a peer cannot buy one WINDOW_UPDATE (and one flush) per
   * DATA frame it sends. Each frame is guarded exactly like the single-frame
   * variant - non-positive increment, draining/closed connection, and a
   * per-stream phase gate that refuses credit for a stream that is gone or no
   * longer receiving.
   */
  def writeWindowUpdates(streamId: Int, streamIncrement: Int, connectionIncrement: Int): (Boolean, Boolean) = {
    if (streamIncrement <= 0 && connectionIncrement <= 0) return (false, false)
    var streamWritten     = false
    var connectionWritten = false
    writeLock.synchronized {
      if (!closed.get() && !control.isGoingAway) {
        if (streamIncrement > 0 && isStreamReceiving(streamId)) {
          output.write(FrameCodec.encode(WindowUpdate(streamId, streamIncrement)).toArray)
          streamWritten = true
        }
        if (connectionIncrement > 0) {
          output.write(FrameCodec.encode(WindowUpdate(0, connectionIncrement)).toArray)
          connectionWritten = true
        }
        if (streamWritten || connectionWritten) output.flush()
      }
    }
    (streamWritten, connectionWritten)
  }

  /**
   * Stream 0 is the connection window; a stream must be open and still
   * receiving data.
   */
  private def isStreamReceiving(streamId: Int): Boolean =
    streamId == 0 || mux.get(streamId).exists(stream => !stream.isClosed && !stream.isHalfClosed)

  def run(onStream: MuxStream[Int, H2Frame, H2Frame] => Unit): Unit = {
    control.startIdleTimer()

    try {
      readConnectionPreface()
      writeFrame(Settings(ack = false, effectiveLocalSettings.filterNot(_.id == Setting.ENABLE_PUSH)), flush = true)

      readFrame() match {
        case Settings(false, settings) =>
          applyPeerSettings(settings)
          writeFrame(Settings(ack = true, Nil), flush = true)
        case other => throw protocolError("Expected client SETTINGS after preface, received: " + other)
      }

      // No connection-level WINDOW_UPDATE is written here on purpose. The RFC
      // 9113 connection window starts at 65535, and announcing a larger one
      // would add a frame to every connection - changing the wire for existing
      // accepted flows. Connection credit therefore fires at half of the
      // window the peer actually sees (see
      // FlowController.ConnectionCreditThreshold), which keeps a large upload
      // moving without any setup frame.

      while (!closed.get()) handleFrame(readFrame(), onStream)
    } catch {
      case _: EOFException => ()
      case _: IOException  => ()
      case NonFatal(error) =>
        shutdown(connectionCancelled("failure: " + error.getMessage))
        throw error
    } finally {
      cancelPendingDeadline()
      control.stopIdleTimer()
      shutdown(connectionCancelled("closed"))
    }
  }

  private def handleFrame(frame: H2Frame, onStream: MuxStream[Int, H2Frame, H2Frame] => Unit): Unit = {
    // Any inbound frame is connection activity: keep the idle timer honest.
    control.resetIdleTimer()
    // Snapshot once: the header-timeout thread nulls pendingHeaders on
    // expiry, so triple-reading the volatile across the match below is a
    // TOCTOU race (NPE/stale-stream mismatch). All branches use the local.
    val pending = pendingHeaders
    if (pending != null) {
      frame match {
        case continuation: Continuation if continuation.streamId == pending.streamId =>
          pending.append(continuation, pendingHeaderCapBytes) match {
            case None       =>
              // Encoded-fragment flood: reset only this stream with CANCEL and
              // discard the partial block so the connection stays usable for
              // sibling streams (mirrors the header-timeout expiry cleanup).
              discardPendingBlock(continuation.streamId)
            case Some(next) =>
              if (continuation.endHeaders) {
                pendingHeaders = null
                cancelPendingDeadline()
                deliverRequestHeaders(next.toHeaders, onStream)
              } else pendingHeaders = next
          }
        case _                                                                       =>
          throw protocolError("Expected CONTINUATION for stream " + pending.streamId + ", received: " + frame)
      }
    } else {
      frame match {
        case headers: Headers if !headers.endHeaders =>
          if (headers.headerBlock.length.toLong > pendingHeaderCapBytes) {
            // A single fragment already over the encoded cap: reset without
            // buffering anything, connection stays usable.
            discardPendingBlock(headers.streamId)
          } else {
            pendingHeaders = PendingHeaders(headers)
            resetPendingStreamId = 0
            startPendingDeadline(headers.streamId)
          }
        case headers: Headers                        => deliverRequestHeaders(headers, onStream)
        case c: Continuation if c.streamId == resetPendingStreamId && resetPendingStreamId != 0 =>
          () // Trailing CONTINUATION for a flood/timed-out header block already reset; ignore per 5.1 tolerance.
        case c: Continuation if isKnownStream(c.streamId) =>
          () // Trailing CONTINUATION after a timed-out header block was reset; ignore per 5.1 tolerance.
        case _: Continuation => throw protocolError("Unexpected CONTINUATION frame without open header block")
        case other if other.streamId == 0 => handleConnectionFrame(other)
        case other                        => deliverStreamFrame(other, onStream)
      }
    }
  }

  /**
   * Records the peer's SETTINGS and applies an advertised
   * SETTINGS_INITIAL_WINDOW_SIZE to the send-side stream windows (RFC 9113
   * section 6.5.2). The configured send window acts as a cap: the peer's value
   * is honoured when it narrows the window (a smaller advertised window is the
   * overrun case); a larger advertised value does not widen the sender past the
   * configured cap. An absent setting leaves the windows unchanged (the RFC
   * default is 65535, which is also the default configured value). A value
   * outside [0, 2^31-1], or an adjusted window above 2^31-1, is a connection
   * error of type FLOW_CONTROL_ERROR.
   */
  private def applyPeerSettings(settings: List[Setting]): Unit = {
    peerSettings = settings
    settings.collectFirst { case Setting(Setting.INITIAL_WINDOW_SIZE, value) => value }.foreach { advertised =>
      if (advertised < 0L || advertised > Int.MaxValue.toLong)
        throw connectionFlowControlError("Invalid SETTINGS_INITIAL_WINDOW_SIZE: " + advertised)
      val effective = math.min(advertised, flowController.configuredSendInitialWindow.toLong).toInt
      try flowController.applyInitialWindowSize(effective)
      catch {
        case error: FlowController.FlowControlException =>
          throw connectionFlowControlError(error.getMessage)
      }
    }
  }

  private def handleConnectionFrame(frame: H2Frame): Unit =
    frame match {
      case Settings(false, settings)  =>
        applyPeerSettings(settings)
        writeFrame(Settings(ack = true, Nil), flush = true)
      case Settings(true, _)          => settingsAcknowledged = true
      case Ping(false, data)          => writeFrame(Ping(ack = true, data), flush = true)
      case Ping(true, _)              => ()
      case GoAway(lastStreamId, _, _) =>
        lastGoAwayStreamId = lastStreamId
        // Record the peer's GOAWAY on every live stream: above the
        // last-stream-id the stream can never be processed (REFUSED_STREAM), the
        // rest keep draining. The wire consequence - no new streams, close the
        // connection - stays in the connection; the machine only derives the
        // per-stream phase.
        recordGoAway(lastStreamId)
        closed.set(true)
      case wu: WindowUpdate           =>
        applyIncomingWindowUpdate(wu)
      case _                          =>
        throw protocolError("Unexpected connection-level frame: " + frame)
    }

  private def deliverRequestHeaders(headers: Headers, onStream: MuxStream[Int, H2Frame, H2Frame] => Unit): Unit = {
    // Always decode (advances the shared decoder's table in wire order), but store only the
    // first HEADERS on a stream: a later HEADERS is trailers and must not overwrite the request.
    // The stream's lifecycle decides which one this is: once its machine has seen the head the
    // stream is no longer idle, so every later HEADERS is trailers (RFC 9113 8.1). A block that
    // arrives before the stream is registered (the one that is about to open it) is initial by
    // the same rule the mux applied before the machine existed. HEADERS for a stream this
    // endpoint already reset (a trailing block racing the reset) must not be stored as a new
    // request: decode it for HPACK order and let deliverOpenedFrame drop it per 5.1 tolerance.
    val lifecycle               = streamLifecycles.get(headers.streamId)
    val closedStreamHeaders     = isHeadersForClosedStream(headers.streamId)
    val isInitialRequestHeaders =
      !closedStreamHeaders && (if (lifecycle == null) isNewClientStream(headers.streamId) else lifecycle.isIdle)
    hpackCodec.decode(headers.headerBlock) match {
      case Right(fields) =>
        val validateAsTrailers =
          !isInitialRequestHeaders && !closedStreamHeaders && lifecycle != null &&
            (lifecycle.phase == Phase.Open || lifecycle.phase == Phase.HalfClosedLocal)
        if (!closedStreamHeaders && (isInitialRequestHeaders || validateAsTrailers)) {
          // RFC 7540 6.5.2: a header list larger than maxHeaderListSize is a
          // stream error of type ENHANCE_YOUR_CALM. Applies to request
          // trailers too, not just the initial block.
          if (H2Connection.headerListSize(fields) > maxHeaderListSize.toLong) {
            rejectHeaders(headers.streamId, H2Error.Code.ENHANCE_YOUR_CALM)
            return
          }
          if (isInitialRequestHeaders) decodedRequestHeaders.put(headers.streamId, fields)
          else if (fields.exists(field => H2Connection.forbiddenTrailerField(field.name))) {
            rejectHeaders(headers.streamId, H2Error.Code.PROTOCOL_ERROR)
            return
          }
        }
      case Left(error)   => throw protocolError("Failed to decode HPACK request header block: " + error)
    }
    deliverStreamFrame(headers, onStream)
  }

  private def deliverStreamFrame(frame: H2Frame, onStream: MuxStream[Int, H2Frame, H2Frame] => Unit): Unit =
    frame match {
      // RFC 9113 section 5.1 explicitly permits WINDOW_UPDATE/PRIORITY/RST_STREAM on a stream
      // that is already half-closed(remote) or fully closed - including after the stream has
      // been fully removed from the mux (both directions closed, which a fast handler can reach
      // before the connection thread gets around to reading the next frame off the wire).
      // Resolving such a stream via `existingStream` (which throws when the mux has no matching
      // entry) would surface a spurious protocol error here, tearing down the whole connection -
      // including any other stream with a legitimate response still in flight. PRIORITY carries
      // no state at all and is additionally permitted even on a stream id that was never opened
      // ("idle", per RFC 9113 5.1), so it never needs to resolve a stream. WINDOW_UPDATE and
      // RST_STREAM on a stream id that was genuinely never opened remain real protocol
      // violations (see "RST_STREAM for unknown stream causes protocol error"), so only stream
      // ids that were opened at some point (tracked via highestStreamId) take the tolerant path.
      case _: Priority                                                    => ()
      case wu: WindowUpdate if isKnownStream(wu.streamId)                 => applyIncomingWindowUpdate(wu)
      case rst: RstStream if isKnownStream(rst.streamId)                  =>
        // Peer abort: the machine closes that stream quietly (no echo RST is
        // owed), then the mux entry and the bookkeeping go with it. Close the
        // mux stream before removing the decoded headers so a handler that
        // races the abort and sees the missing headers already observes a
        // closed stream and never emits a reset echo.
        markResetStream(rst.streamId)
        flowController.cancelStream(rst.streamId)
        val lifecycle = streamLifecycles.remove(rst.streamId)
        if (lifecycle != null) lifecycle.onAbort()
        mux.get(rst.streamId).foreach(_.close())
        decodedRequestHeaders.remove(rst.streamId)
        forgetActiveStream(rst.streamId)
      // DATA for a stream that can no longer accept it: the peer reset it, we
      // reset it, or the exchange completed and the fast handler removed the
      // mux entry before the reader thread observed the next frame. RFC 9113
      // section 6.1 makes DATA on a non-open stream a stream error, and the
      // stream no longer exists here, so the only correct action is to drop the
      // payload and keep the connection (plus every sibling stream) alive.
      // Routing these bytes into `existingStream`/`offerInbound` instead would
      // surface "Unknown stream id" or a closed-stream mux error and tear the
      // whole connection down over an upload's in-flight tail.
      case data: Data if isDataForClosedStream(data.streamId)             =>
        discardClosedStreamData(data)
      case headers: Headers if isHeadersForClosedStream(headers.streamId) =>
        ()
      // HEADERS (request trailers) for a stream that can no longer accept
      // frames: a response-first reset can race a trailing HEADERS block
      // already in flight, and the stream is gone from the mux by the time the
      // reader sees it. The block was already HPACK-decoded in wire order
      // (deliverRequestHeaders); drop it instead of re-opening the stream id
      // (which would fail the monotonic check and tear down the connection).
      // Only ids this endpoint actually reset are tolerated; reusing a
      // normally-completed id stays a protocol error.
      case data: Data                                                     =>
        // Charge the payload to the receive windows before it can be buffered:
        // the advertised windows are now enforced, so an overrunning peer is
        // reset (stream window) or torn down (connection window) instead of
        // growing receive-side memory.
        if (chargeInboundData(data)) deliverOpenedFrame(data, onStream)
      case other                                                          =>
        deliverOpenedFrame(other, onStream)
    }

  /**
   * Resolves (or opens) the frame's stream and hands the frame over. Split out
   * of [[deliverStreamFrame]] so DATA can be flow-control-charged before any
   * stream work happens.
   */
  private def deliverOpenedFrame(frame: H2Frame, onStream: MuxStream[Int, H2Frame, H2Frame] => Unit): Unit = {
    val stream =
      frame match {
        case headers: Headers if isNewClientStream(headers.streamId) =>
          // New-stream admission and the graceful-drain GOAWAY publication are
          // serialized by the control's admission gate: a stream either opens
          // here before going-away is published and is covered by the sampled
          // highest id, or observes going-away and is refused with
          // REFUSED_STREAM (RFC 9113 6.8). Over-limit opens never queue: the
          // mux bound (maxConcurrentStreams) is enforced at open by refusing
          // with REFUSED_STREAM, reusing the same refusal path.
          control.withAdmissionGate {
            if (control.isGoingAway) {
              refuseStream(headers.streamId)
              null
            } else {
              val hook = streamAdmissionHook
              if (hook != null) hook.run()
              openStream(headers.streamId, onStream)
            }
          }
        case _                                                       =>
          val existing = mux.get(frame.streamId)
          if (existing.isEmpty) {
            // Frames for a genuinely idle/never-opened stream id are protocol
            // errors; only a known stream that raced a reset/cancel is dropped.
            if (!isKnownStream(frame.streamId))
              throw protocolError("Unknown stream id: " + frame.streamId)
            // A concurrent reset/cancel removed the stream between the
            // closed-stream pre-check and this lookup. DATA was already
            // charged by chargeInboundData: credit it back and keep siblings
            // alive. HEADERS was already HPACK-decoded in wire order: drop it
            // for a locally-reset stream; reusing a normally-completed id is
            // still a protocol error.
            frame match {
              case data: Data       => accountUndelivered(data)
              case headers: Headers =>
                if (!resetStreams.containsKey(headers.streamId))
                  throw protocolError("Unknown stream id: " + headers.streamId)
              case other            =>
                throw protocolError("Unknown stream id: " + other.streamId)
            }
            return
          }
          existing.get
      }

    if (stream eq null) return

    // The machine is the stream's single inbound feeder, and it is fed before
    // the frame reaches the mux queue: the connection's reader thread is the
    // only inbound caller, so the derived phase can never observe a frame the
    // handler has not dequeued yet, and the handler can never dequeue a frame
    // the phase does not account for. The transition's `Out.EndStream` is what
    // ends the peer's half - not the raw frame flag re-inspected here.
    val transition  = feedInbound(frame)
    if (transition != null) {
      // A connection-scope machine failure is the connection's to raise: the
      // machine never writes, but its GOAWAY code must not be dropped.
      transition.out.collectFirst { case Out.GoAway(_, code) =>
        throw connectionStreamError(code, "Stream " + frame.streamId + " failed at connection scope")
      }
      transition.out.collectFirst { case Out.ResetStream(code) => code } match {
        case Some(code) =>
          // The stream can no longer accept this frame (a frame after
          // END_STREAM, a frame on a reset stream). Reset exactly that stream
          // and do not queue the frame: `offerInbound` would reject it and the
          // resulting mux error would cancel every sibling.
          //
          // The frame was already charged to the receive windows by
          // [[chargeInboundData]] (DATA is charged before any stream work), and
          // this branch drops it instead of dequeuing it, so the charge has to
          // be trued up here: exactly once, on the drop path.
          accountUndelivered(frame)
          sendReset(frame.streamId, code)
          return
        case None       => ()
      }
    }
    val endedByPeer =
      if (transition != null) transition.out.contains(Out.EndStream)
      else
        frame match {
          case data: Data       => data.endStream
          case headers: Headers => headers.endStream
          case _                => false
        }
    val queued      = offerInbound(stream, frame)
    // DATA that reached the stream queue is accounted for delivery. Connection
    // credit is classified here (queue/mark time) for streaming, buffered, and
    // undecided streams so one slow consumer cannot stall siblings; per-stream
    // credit stays consumer-paced at pull/dequeue.
    if (queued) accountStreamingDelivery(frame)
    if (endedByPeer) {
      // Offer first, then close the remote half: `offerInbound` rejects a frame
      // once the mux stream is half-closed(remote), so the END_STREAM frame
      // itself must still be delivered before the half-close is signalled.
      stream.signalRemoteClose()
      if (stream.isClosed) {
        forgetActiveStream(frame.streamId)
        streamLifecycles.remove(frame.streamId)
      }
    }
  }

  /**
   * Feeds one inbound frame to the stream's lifecycle and returns the resulting
   * [[Transition]].
   *
   * The `Out` values are the contract, not a boolean: `Out.EndStream` is the
   * connection's only cue to `signalRemoteClose`, and `Out.ResetStream` /
   * `Out.GoAway` must be applied *before* the frame is queued (see
   * [[deliverOpenedFrame]]), so a machine-decided stream error never reaches
   * `offerInbound` and takes its siblings down.
   *
   * Returns `null` when the stream has no lifecycle entry (a stream this
   * connection no longer tracks); the caller then falls back to the frame's own
   * END_STREAM flag, because derived bookkeeping must never be the reason a
   * legal frame is dropped.
   */
  private def feedInbound(frame: H2Frame): Transition[H2State, Out] = {
    val lifecycle = streamLifecycles.get(frame.streamId)
    if (lifecycle != null) lifecycle.onInboundTransition(frame) else null
  }

  /**
   * Feeds an inbound GOAWAY to every live stream's machine (bookkeeping only).
   */
  private def recordGoAway(lastStreamId: Int): Unit = {
    val iterator = streamLifecycles.values().iterator()
    while (iterator.hasNext) iterator.next().onGoAway(lastStreamId)
  }

  /**
   * Charges one inbound DATA frame to the receive windows. Returns true when
   * the frame may be delivered; a stream-window overrun resets that stream (RFC
   * 9113 6.9.1 stream error) and drops the frame, a connection-window overrun
   * fails the connection with GOAWAY(FLOW_CONTROL_ERROR).
   */
  private def chargeInboundData(data: Data): Boolean = {
    val padded  = FlowController.paddedLength(data)
    val outcome = flowController.onDataReceived(data.streamId, padded)
    if (outcome.connectionExceeded)
      throw connectionFlowControlError(
        "Inbound DATA on stream " + data.streamId + " overran the connection receive window",
      )
    if (outcome.streamExceeded) {
      sendReset(data.streamId, H2Error.Code.FLOW_CONTROL_ERROR)
      // The frame already charged the connection window before the stream
      // verdict. Return those bytes as connection credit (and emit the
      // increment when it is due): otherwise every stream RST leaks connection
      // window and a later, unrelated frame would trip a false
      // connection-level FLOW_CONTROL_ERROR.
      emitConnectionCredit()
      false
    } else true
  }

  /**
   * RFC 9113 6.9.1 connection-level flow-control violation: send
   * GOAWAY(FLOW_CONTROL_ERROR) best effort, then let the reader loop tear the
   * socket down (the returned IOException ends `run`). The connection cannot
   * continue: window state is unrecoverable for the peer.
   */
  private def connectionFlowControlError(message: String): IOException =
    connectionStreamError(H2Error.Code.FLOW_CONTROL_ERROR, message)

  /**
   * RFC 9113 connection error with a specific code (a machine
   * `Out.GoAway(code)` or a connection-level flow-control violation): send
   * GOAWAY best effort, then let the reader loop tear the socket down.
   */
  private def connectionStreamError(code: H2Error.Code, message: String): IOException = {
    try control.sendGoAway(highestStreamId, code)
    catch {
      case NonFatal(_) => ()
    }
    protocolError(message)
  }

  /**
   * True when `streamId` is a client-initiated odd stream id that was opened or
   * consumed at some point in this connection's lifetime. RFC 9113 5.1
   * tolerates trailing WINDOW_UPDATE/RST_STREAM for such streams; wrong-parity,
   * skipped, or never-opened ids remain "idle" protocol errors.
   */
  private def isKnownStream(streamId: Int): Boolean =
    streamId > 0 && (streamId & 1) == 1 && openedStreams.containsKey(streamId)

  private def rememberOpenedStream(streamId: Int): Unit = {
    openedStreams.put(streamId, java.lang.Boolean.TRUE)
    pruneStreamTracking(openedStreams)
  }

  private def pruneStreamTracking(map: ConcurrentHashMap[Int, java.lang.Boolean]): Unit =
    if (map.size > H2Connection.ResetTrackingCap) {
      val cutoff   = highestStreamId - H2Connection.ResetTrackingCap
      val iterator = map.keySet().iterator()
      while (iterator.hasNext) if (iterator.next().intValue <= cutoff) iterator.remove()
    }

  /**
   * True when a DATA frame's stream can no longer accept data: the stream id
   * was opened at some point and its mux entry is gone (peer RST, local RST, or
   * a completed exchange) or already closed. A DATA frame for a stream id that
   * was never opened is *not* covered here: that is the RFC 9113 section 5.1
   * "idle" state, still a connection error, and stays on the fatal path below.
   */
  private def isDataForClosedStream(streamId: Int): Boolean =
    isKnownStream(streamId) && !mux.get(streamId).exists(stream => !stream.isClosed)

  /**
   * HEADERS for a stream this endpoint reset and that is now closed/removed.
   */
  private def isHeadersForClosedStream(streamId: Int): Boolean =
    resetStreams.containsKey(streamId) && isKnownStream(streamId) &&
      !mux.get(streamId).exists(stream => !stream.isClosed)

  /**
   * Drops DATA that arrived after its stream was reset or removed. The bytes
   * are retained nowhere: an aborted upload's tail must not be able to grow
   * receive-side memory. Only the connection receive window applies (the stream
   * no longer exists), and since the drain consumes the bytes they are credited
   * straight back to the connection pool.
   */
  private def discardClosedStreamData(frame: Data): Unit = {
    val outcome = flowController.onOrphanDataReceived(FlowController.paddedLength(frame))
    if (outcome.connectionExceeded)
      throw connectionFlowControlError(
        "Orphan DATA on closed stream " + frame.streamId + " overran the connection receive window",
      )
    emitConnectionCredit()
  }

  private def emitConnectionCredit(): Unit = {
    val increment = flowController.takeConnectionCredit()
    if (increment > 0 && writeWindowUpdate(0, increment))
      flowController.onCreditEmitted(0, increment)
  }

  private def applyIncomingWindowUpdate(frame: WindowUpdate): Unit =
    try flowController.applyWindowUpdate(frame.streamId, frame.increment)
    catch {
      case _: NoSuchElementException =>
        () // Stream already fully closed and deregistered from flow control - RFC 9113 5.1 tolerance.
      case _: FlowController.FlowControlException if frame.streamId != 0 =>
        // Stream-level overflow is a stream error of type FLOW_CONTROL_ERROR
        // (RFC 9113 6.9.1): reset the stream, keep the connection alive.
        // Connection-level (streamId 0) overflow still propagates as a
        // connection error and tears the connection down.
        sendReset(frame.streamId, H2Error.Code.FLOW_CONTROL_ERROR)
    }

  /**
   * Sends RST_STREAM via the single T5 send site
   * ([[H2ConnectionControl.sendRstStream]], which shares this connection's
   * `writeLock` by construction — see the `control` wiring above — so frame
   * bytes and mux cancellation keep the exact same lock, order, and error code
   * as a direct write). `sendRstStream` tolerates absent mux entries
   * (pre-stream refusals/rejections). Before the wire write this publishes the
   * reset marker and cleans active-stream, lifecycle, decoded-header and
   * flow-control tracking; a write failure still cancels the mux entry.
   */
  private[h2] def sendReset(streamId: Int, errorCode: H2Error.Code): Unit = {
    // Publish locally-reset tracking before cancelling/writing the RST so a
    // concurrent reader that sees the mux entry vanish treats racing DATA or
    // trailing HEADERS as closed-stream frames instead of a protocol error.
    markResetStream(streamId)
    forgetActiveStream(streamId)
    streamLifecycles.remove(streamId)
    decodedRequestHeaders.remove(streamId)
    flowController.cancelStream(streamId)
    try control.sendRstStream(streamId, errorCode)
    catch {
      case _: NoSuchElementException => ()
      case NonFatal(_)               =>
        // The wire write failed; still cancel the mux entry locally.
        try mux.cancel(streamId, MuxError.Cancelled(streamId, errorCode.toString))
        catch { case NonFatal(_) => () }
    }
  }

  private def markResetStream(streamId: Int): Unit = {
    rememberOpenedStream(streamId)
    resetStreams.put(streamId, java.lang.Boolean.TRUE)
    pruneStreamTracking(resetStreams)
  }

  /**
   * Rejects an over-limit header block before any stream exists for it: no mux
   * entry to cancel, but the id is consumed so a later reuse trips the
   * monotonic stream-id check in openStream instead of opening fresh.
   */
  private def rejectHeaders(streamId: Int, errorCode: H2Error.Code): Unit = {
    sendReset(streamId, errorCode)
    if (streamId > highestStreamId) highestStreamId = streamId
    rememberOpenedStream(streamId)
  }

  /**
   * Claims an incomplete header block's discard and resets its stream with
   * CANCEL: the single cleanup for the flood-cap and header-timeout paths. The
   * RST goes through [[sendReset]], so the locally-reset marker and map cleanup
   * are published exactly like every other local reset; the id is consumed so a
   * later reuse trips the monotonic stream-id check, and trailing in-flight
   * CONTINUATIONs/HEADERS are tolerated per RFC 9113 section 5.1.
   */
  private def discardPendingBlock(streamId: Int): Unit = {
    cancelPendingDeadline()
    if (takePendingDiscard(streamId, freshOk = true)) sendReset(streamId, H2Error.Code.CANCEL)
  }

  /**
   * Header-fragment (slow-loris) deadline for an incomplete header block.
   * Reuses the shared `H2ConnectionControl.scheduleTimeoutRst` mechanism
   * (virtual-thread sleep, never a ZIO fiber; single shared wire-write lock).
   * Pre-open blocks have no mux entry yet, so `requireOpenStream = false` and
   * expiry predicates purely on the block still being pending. On expiry the
   * stream is reset with CANCEL and the partial block discarded so the
   * connection stays usable for sibling streams.
   */
  private def startPendingDeadline(streamId: Int): Unit = {
    cancelPendingDeadline()
    if (headerTimeoutMs <= 0L) return
    pendingTimer = control.scheduleTimeoutRst(
      streamId,
      headerTimeoutMs,
      H2Error.Code.CANCEL,
      () => takePendingDiscard(streamId, freshOk = false),
      requireOpenStream = false,
    )
  }

  /**
   * Claims the discard of the incomplete header block for `streamId` and
   * reports whether this claimer owes the RST: records the discard (nulls the
   * block, consumes the id like `rejectHeaders` so a later reuse trips the
   * monotonic stream-id check, arms trailing-CONTINUATION tolerance via
   * `resetPendingStreamId` per RFC 9113 section 5.1) once, exactly-once across
   * the reader-side flood discard and the timer-thread expiry. The first claim
   * wins — a buffered block, or (reader only, `freshOk`) a fresh single
   * fragment already over the cap that was never buffered; the loser observes
   * the recorded id and stands down, so exactly one RST goes out per discarded
   * block. The timer never claims fresh (`freshOk = false`): a
   * normally-completed block records no id, and must not draw a spurious RST. A
   * pending block for another stream is never claimed (unreachable by protocol:
   * no other frame may intervene before the block completes).
   *
   * Best-effort like the upstream request-timer cancel race: a CONTINUATION
   * completing the block in the same instant as the expiry may still lose to a
   * concurrently-claiming timer.
   */
  private def takePendingDiscard(streamId: Int, freshOk: Boolean): Boolean = {
    val pending = pendingHeaders
    if (pending != null && pending.streamId != streamId) return false
    if (pending == null && (!freshOk || resetPendingStreamId == streamId)) return false
    pendingHeaders = null
    resetPendingStreamId = streamId
    forgetActiveStream(streamId)
    streamLifecycles.remove(streamId)
    if (streamId > highestStreamId) highestStreamId = streamId
    rememberOpenedStream(streamId)
    true
  }

  private def cancelPendingDeadline(): Unit = {
    val timer = pendingTimer
    if (timer != null) {
      pendingTimer = null
      timer.cancel(true)
    }
  }

  /**
   * Encoded-byte budget for one buffered (incomplete) header block: a multiple
   * of the advertised decoded budget. HPACK encoding can expand relative to
   * decoded size, so the wire cap is a multiple rather than the decoded limit
   * itself; past it the peer is flooding and the stream is reset with CANCEL.
   */
  private def pendingHeaderCapBytes: Long = maxHeaderListSize.toLong * 4L

  /**
   * Refuses a new stream opened after our GOAWAY (RFC 9113 6.8): the client
   * must treat it as never processed and may retry on a new connection.
   */
  private def refuseStream(streamId: Int): Unit = {
    sendReset(streamId, H2Error.Code.REFUSED_STREAM)
    if (streamId > highestStreamId) highestStreamId = streamId
    rememberOpenedStream(streamId)
  }

  /**
   * RFC 9113 6.8 graceful shutdown: runs on the control's idle-timer virtual
   * thread after GOAWAY was sent. In-flight streams keep draining through the
   * writer loop during the drain period, then the connection closes.
   *
   * The sleep is a deadline loop, not a single interruptible sleep:
   * `resetIdleTimer` interrupts this thread on every inbound frame, including
   * frames that arrive during the drain itself (a post-GOAWAY HEADERS refused
   * with REFUSED_STREAM, a late RST). A single sleep would collapse the drain
   * on the first such frame and close TCP under in-flight streams — and under
   * the very RST the refusal path just wrote. Interrupts are absorbed until the
   * full drain period elapses, and the interrupt status is restored on exit so
   * structured shutdown upstream still observes it.
   *
   * The loop exits early once the connection is fully drained — `activeStreams`
   * empty and no per-stream handler thread still running. Both halves matter: a
   * client RST removes the stream entry eagerly while its handler thread may
   * still be mid-response (its abort RST echo is written from that thread), so
   * exiting on an empty stream map alone would close TCP under the echo. Sleeps
   * run in 1ms quanta (matching the writer park) so a drain that completes
   * mid-period is observed promptly.
   */
  private[h2] def initiateGracefulShutdown(): Unit = {
    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainTimeoutMs.max(0L))
    var remaining     = deadlineNanos - System.nanoTime()
    var interrupted   = false
    while (remaining > 0L && (!hasActiveStreams || !activeHandlers.isEmpty)) {
      try {
        TimeUnit.NANOSECONDS.sleep(math.min(remaining, 1000000L))
      } catch {
        case _: InterruptedException => interrupted = true
      }
      remaining = deadlineNanos - System.nanoTime()
    }
    if (interrupted) Thread.currentThread().interrupt()
    shutdown(connectionCancelled("idle timeout"))
  }

  private def openStream(
    streamId: Int,
    onStream: MuxStream[Int, H2Frame, H2Frame] => Unit,
  ): MuxStream[Int, H2Frame, H2Frame] | Null = {
    if ((streamId & 1) == 0 || streamId <= highestStreamId)
      throw protocolError("Invalid client-initiated stream id: " + streamId)

    mux.open(streamId) match {
      case _: MuxError.CapacityExceeded             =>
        // Bound proved: the mux never queues past maxConcurrentStreams — the
        // open is refused on the wire (retryable) instead of buffering
        // unboundedly or tearing the connection down.
        refuseStream(streamId)
        null
      case error: MuxError                          =>
        throw protocolError("Mux open failed: " + error)
      case stream: MuxStream[Int, H2Frame, H2Frame] =>
        highestStreamId = streamId
        rememberOpenedStream(streamId)
        flowController.registerStream(streamId)
        registerActiveStream(streamId, stream)
        streamLifecycles.put(streamId, H2StreamLifecycle.open(streamId))

        // Registered before start so the GOAWAY drain never observes a fully
        // idle connection while a handler is still spawning: an entry present
        // without a live thread only ever extends the drain to its deadline.
        val handler = Thread
          .ofVirtual()
          .name("zio-http-h2-stream-" + streamId)
          .unstarted(runnable {
            var completed = false
            try {
              onStream(stream)
              completed = true
            } finally {
              if (!completed) {
                if (!stream.isClosed) stream.close()
                forgetActiveStream(streamId)
                streamLifecycles.remove(streamId)
              }
              activeHandlers.remove(Thread.currentThread())
            }
          })
        activeHandlers.add(handler)
        try handler.start()
        catch {
          case NonFatal(error) =>
            activeHandlers.remove(handler)
            throw error
        }

        stream
    }
  }

  /**
   * Bookkeeping for the local half of a stream: the terminal frame (HEADERS or
   * DATA carrying END_STREAM) is now on the wire, so the machine's local half
   * closes exactly where the mux half-close happens. Locally written RST_STREAM
   * frames go through [[sendReset]]/[[H2ConnectionControl.sendRstStream]].
   *
   * The half-close calls and the `activeStreams` removal stay here: the mux
   * facts are authoritative and the machine only derives the phase from them.
   */
  private def markLocalFrameWrite(stream: MuxStream[Int, H2Frame, H2Frame], frame: H2Frame): Unit = {
    val lifecycle = streamLifecycles.get(stream.id)
    frame match {
      case data: Data if data.endStream          =>
        if (lifecycle != null) lifecycle.onLocalEnd()
        stream.halfClose()
      case headers: Headers if headers.endStream =>
        if (lifecycle != null) lifecycle.onLocalEnd()
        stream.halfClose()
      case _                                     => ()
    }
    if (stream.isClosed) {
      forgetActiveStream(stream.id)
      streamLifecycles.remove(stream.id)
    }
  }

  private def readConnectionPreface(): Unit = {
    val preface = new Array[Byte](ClientPreface.length)
    readFully(preface, 0, preface.length)
    if (!java.util.Arrays.equals(preface, ClientPreface))
      throw protocolError("Invalid HTTP/2 client preface")
  }

  private def readFrame(): H2Frame = {
    while (true) {
      FrameCodec.decode(readBuffer) match {
        case Right((frame, rest))           =>
          readBuffer = rest
          // Release a grown scratch buffer so an idle connection that once saw a
          // large frame goes back to the small footprint.
          if (readScratch.length > readBufferSize) readScratch = new Array[Byte](readBufferSize)
          return frame
        case Left(H2Error.InsufficientData) => appendInput(grow = readBuffer.nonEmpty)
        case Left(error)                    => throw protocolError("Failed to decode frame: " + error)
      }
    }
    throw protocolError("Unreachable frame read state")
  }

  private def appendInput(grow: Boolean): Unit = {
    if (grow && readScratch.length < maxReadBufferSize) {
      readScratch = new Array[Byte](math.min(readScratch.length * 2, maxReadBufferSize))
    }
    val read = input.read(readScratch)
    if (read < 0) throw new EOFException("Connection closed while reading HTTP/2 frame")
    readBuffer = readBuffer ++ Chunk.fromArray(java.util.Arrays.copyOf(readScratch, read))
  }

  private def readFully(bytes: Array[Byte], offset: Int, length: Int): Unit = {
    var total = 0
    while (total < length) {
      val read = input.read(bytes, offset + total, length - total)
      if (read < 0) throw new EOFException("Connection closed while reading HTTP/2 preface")
      total += read
    }
  }

  private def writeFrame(frame: H2Frame, flush: Boolean): Unit = {
    val bytes = FrameCodec.encode(frame).toArray
    writeLock.synchronized {
      output.write(bytes)
      if (flush) output.flush()
    }
  }

  /**
   * Offers one inbound frame to its stream, with **bounded backpressure** on a
   * full queue instead of a connection-fatal error.
   *
   * The mux inbound queue is bounded by *frame count*, while flow control is
   * bounded by *bytes*: a peer may legally spend its whole 64 KiB window on
   * 65536 one-byte DATA frames, which is 256 times the queue depth. Failing the
   * connection on `QueueFull` therefore lets the peer's framing choice - not a
   * protocol violation - tear down every stream on the connection.
   *
   * The reader waits for the stream's own consumer to make room (spin briefly,
   * then park). The wait is bounded by
   * [[H2Connection.InboundQueueOfferTimeoutMs]]; a stream whose handler still
   * has not drained is reset with `ENHANCE_YOUR_CALM` (RFC 9113 section 11.2,
   * excessive load), which is a per-stream outcome: siblings and the connection
   * survive, and receive memory stays bounded by the queue plus one frame. The
   * frame is accounted as dequeued either way, so the connection receive window
   * is never shrunk by a frame that was dropped instead of delivered.
   */
  private def offerInbound(stream: MuxStream[Int, H2Frame, H2Frame], frame: H2Frame): Boolean = {
    var error = offerError(stream.offerInbound(frame))
    if (error eq null) return true
    if (!error.isInstanceOf[MuxError.QueueFull]) {
      // The stream can close between the caller's pre-check and this offer: a
      // handler may have answered and reset the stream (response-first), the
      // exchange may have completed, or the stream may have been cancelled
      // while this frame was in flight. That is a closed-stream outcome, not a
      // connection error - drop the frame, credit it back, keep siblings alive.
      error match {
        case _: MuxError.StreamClosed | _: MuxError.Cancelled =>
          accountUndelivered(frame)
          return false
        case _                                                =>
          throw protocolError("Failed to deliver frame to stream " + stream.id + ": " + error)
      }
    }

    val deadline = System.nanoTime() + H2Connection.InboundQueueOfferTimeoutNanos
    var attempt  = 0
    // Retry only while the queue is the reason and the stream is still there:
    // a stream that closed mid-wait is a plain drop, never a connection error.
    while (error ne null) {
      val queueFull = error.isInstanceOf[MuxError.QueueFull]
      if (!queueFull || stream.isClosed) {
        accountUndelivered(frame)
        return false
      }
      if (System.nanoTime() >= deadline) {
        // The handler is not draining: shed this stream, never the connection.
        accountUndelivered(frame)
        sendReset(stream.id, H2Error.Code.ENHANCE_YOUR_CALM)
        return false
      }
      attempt += 1
      if (attempt <= H2Connection.InboundQueueSpinAttempts) Thread.onSpinWait()
      else LockSupport.parkNanos(H2Connection.InboundQueueParkNanos)
      error = offerError(stream.offerInbound(frame))
    }
    true
  }

  /**
   * Credits the connection receive window for DATA that reached a stream's
   * queue on a streaming/buffered stream, and remembers the bytes of a frame
   * queued before the delivery mode was decided so the body cursor can claim
   * them when it pulls (or the stream teardown credits them).
   *
   * Only the connection level is affected here: the per-stream window stays
   * consumer-paced on purpose (see `FlowController.markStreaming`). Buffered
   * streams are classified at queue/mark time too, and their per-stream credit
   * is granted when `H2RequestBody.readAll` dequeues frames. Recorded bytes
   * before a mode is decided are claimed by `markStreaming`/`markBuffered`, a
   * cursor pull, or teardown so no connection credit is lost.
   */
  private def accountStreamingDelivery(frame: H2Frame): Unit =
    frame match {
      case data: Data =>
        val padded = FlowController.paddedLength(data)
        if (flowController.onStreamingDelivery(data.streamId, padded)) emitConnectionCredit()
      case _          => ()
    }

  /**
   * Accounts a charged frame that will never be delivered: the bytes left the
   * wire and the receive window, so they must be credited back to the
   * connection pool rather than leaking window. The stream-level window is not
   * touched (the stream is reset, closed, or its queue overflowed), and the
   * connection increment is emitted immediately when due.
   */
  private def accountUndelivered(frame: H2Frame): Unit =
    frame match {
      case data: Data =>
        // DATA was charged at arrival and will never reach a handler: credit
        // the connection pool immediately without touching any stream window.
        flowController.onRejectedData(FlowController.paddedLength(data))
        emitConnectionCredit()
      case _          => ()
    }

  /**
   * Non-allocating `MuxError` probe for the `Unit | MuxError` that
   * `MuxStream.offerInbound` returns: `null` means the frame was queued.
   */
  private def offerError(result: Unit | MuxError): MuxError =
    result match {
      case error: MuxError => error
      case _               => null
    }

  private def isNewClientStream(streamId: Int): Boolean =
    mux.get(streamId).isEmpty && streamId > highestStreamId

  private def shutdown(reason: MuxError): Unit = {
    control.stopIdleTimer()
    // The connection is dead: fail fast every thread parked in a flow-control
    // wait instead of letting it sleep to its deadline.
    flowController.invalidate()
    if (closed.compareAndSet(false, true)) {
      mux.closeAll(reason)
      closeQuietly(input)
      closeQuietly(output)
    } else {
      mux.closeAll(reason)
      closeQuietly(input)
      closeQuietly(output)
    }
  }

}

private object H2Connection {
  private val ClientPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)

  /**
   * Control-flow marker thrown by direct response HEADERS writes when the
   * stream was reset/closed after the pre-send probe. Mapped to the transport's
   * response-aborted path so no HEADERS follows an RST_STREAM on the wire.
   */
  private[h2] final class StreamClosed extends RuntimeException("HTTP/2 stream closed before response headers") {
    override def fillInStackTrace(): Throwable = this
  }

  /**
   * Upper bound on locally-reset stream ids remembered for RFC 9113 section 5.1
   * frame tolerance; older ids are pruned once the monotonic stream id moves
   * on.
   */
  val ResetTrackingCap: Int = 8192

  /**
   * Bound on how long the reader waits for space in one stream's inbound queue
   * before it sheds that stream (RST_STREAM `ENHANCE_YOUR_CALM`) instead of
   * failing the connection. A peer that fragments a legal body into tiny DATA
   * frames can exceed the mux queue depth (256 messages) while staying well
   * inside its byte window; the consumer normally drains within microseconds,
   * so this bound only fires for a handler that has stopped reading.
   */
  val InboundQueueOfferTimeoutMs: Long            = 5000L
  private val InboundQueueOfferTimeoutNanos: Long = TimeUnit.MILLISECONDS.toNanos(InboundQueueOfferTimeoutMs)

  /**
   * Spin attempts before the reader parks; keeps the common burst case
   * syscall-free.
   */
  private val InboundQueueSpinAttempts: Int = 1024

  /** Park slice between offer retries once spinning is exhausted. */
  private val InboundQueueParkNanos: Long = 20000L

  /**
   * Builds the SETTINGS payload to advertise from a single [[Http2Config]]
   * source: 0x3 MAX_CONCURRENT_STREAMS, 0x4 INITIAL_WINDOW_SIZE, 0x5
   * MAX_FRAME_SIZE, 0x6 MAX_HEADER_LIST_SIZE, plus 0x1 HEADER_TABLE_SIZE 4096.
   * ENABLE_PUSH is never advertised (the send site filters it out as before).
   */
  def settingsFor(config: Http2Config): List[Setting] =
    settingsFor(
      config.maxConcurrentStreams,
      config.initialWindowSize,
      config.maxFrameSize,
      Some(config.maxHeaderListSize),
    )

  /**
   * Decoded header-list size per RFC 7540 6.5.2: the sum, over every entry, of
   * name length plus value length plus 32 octets of framing overhead.
   */
  def headerListSize(fields: List[HeaderField]): Long =
    fields.foldLeft(0L) { (total, field) =>
      total +
        field.name.getBytes(StandardCharsets.UTF_8).length +
        field.value.getBytes(StandardCharsets.UTF_8).length + 32L
    }

  /**
   * Request trailer fields that are forbidden: pseudo-headers and
   * connection/framing/routing controls. Normal trailer fields are validated
   * and then dropped before reaching a handler.
   */
  def forbiddenTrailerField(name: String): Boolean = {
    val lower = name.toLowerCase(java.util.Locale.ROOT)
    lower.startsWith(":") ||
    lower == "content-length" ||
    lower == "transfer-encoding" ||
    lower == "host" ||
    lower == "connection" ||
    lower == "keep-alive" ||
    lower == "proxy-connection" ||
    lower == "upgrade" ||
    lower == "te" ||
    lower == "trailer"
  }

  def settingsFor(
    maxConcurrentStreams: Int,
    initialWindowSize: Int,
    maxFrameSize: Int,
    maxHeaderListSize: Option[Int],
  ): List[Setting] = {
    if (maxFrameSize < H2Settings.MinimumMaxFrameSize || maxFrameSize > H2Settings.MaximumMaxFrameSize)
      throw new IllegalArgumentException("maxFrameSize must be in [16384,16777215]")
    if (initialWindowSize < 0 || initialWindowSize.toLong > Int.MaxValue)
      throw new IllegalArgumentException("initialWindowSize must be in [0, 2147483647]")
    List(
      Setting(Setting.HEADER_TABLE_SIZE, H2Settings.DefaultHeaderTableSize),
      Setting(Setting.MAX_CONCURRENT_STREAMS, maxConcurrentStreams.toLong),
      Setting(Setting.INITIAL_WINDOW_SIZE, initialWindowSize.toLong),
      Setting(Setting.MAX_FRAME_SIZE, maxFrameSize.toLong),
    ) ++ maxHeaderListSize.map(size => Setting(Setting.MAX_HEADER_LIST_SIZE, size.toLong)).toList
  }

  /**
   * One incomplete (CONTINUATION-fragmented) header block. Fragments are
   * buffered as a chunk list (newest first) and concatenated exactly once in
   * `toHeaders`, so N CONTINUATIONs cost O(total bytes) instead of the O(N *
   * total) quadratic copy a per-append `++` would pay within the cap. Empty
   * fragments contribute no bytes and are skipped, so a flood of empty
   * CONTINUATIONs cannot grow the list without tripping the byte cap either.
   * `totalLength` tracks the encoded bytes for the cap check without walking
   * the list. Byte content delivered to `toHeaders` is identical to eager
   * concatenation in arrival order.
   */
  private final case class PendingHeaders(
    streamId: Int,
    fragments: List[Chunk[Byte]],
    totalLength: Long,
    endStream: Boolean,
    priority: Option[Priority],
    padLength: Int,
  ) {
    def append(frame: H2Frame.Continuation, capBytes: Long): Option[PendingHeaders] =
      if (frame.headerBlock.isEmpty) Some(this)
      else {
        val next = totalLength + frame.headerBlock.length.toLong
        if (next > capBytes) None
        else Some(copy(fragments = frame.headerBlock :: fragments, totalLength = next))
      }

    def toHeaders: H2Frame.Headers = {
      val combined = fragments.reverse.foldLeft(Chunk.empty[Byte])(_ ++ _)
      H2Frame.Headers(streamId, combined, endStream, endHeaders = true, priority, padLength)
    }
  }

  private object PendingHeaders {
    def apply(frame: H2Frame.Headers): PendingHeaders =
      PendingHeaders(
        frame.streamId,
        List(frame.headerBlock),
        frame.headerBlock.length.toLong,
        frame.endStream,
        frame.priority,
        frame.padLength,
      )
  }

  private def runnable(body: => Unit): Runnable =
    new Runnable {
      def run(): Unit = body
    }

  private def protocolError(message: String): IOException =
    new IOException(message)

  private def closeQuietly(resource: AutoCloseable): Unit =
    if (resource != null) {
      try resource.close()
      catch {
        case NonFatal(_) => ()
      }
    }

  private def connectionCancelled(reason: String): MuxError =
    MuxError.Cancelled("connection", reason)
}
