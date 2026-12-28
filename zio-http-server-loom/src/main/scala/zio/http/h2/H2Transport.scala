package zio.http.h2

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.mux.{MuxEmpty, MuxError, MuxStream}
import zio.blocks.streams.RequestBodyChunkStream
import zio.blocks.telemetry.{AttributeValue, ConsoleLogRecordProcessor, LoggerProvider, metric}

import zio.http.h2.H2Frame.{Data, Headers, WindowUpdate}
import zio.http.h2.hpack.{HeaderField, HpackCodec}
import zio.http.{
  BindAddress,
  Body,
  BodyDeliveryPolicy,
  BodyForwarding,
  BodyStream,
  BoundAddress,
  BoundConnector,
  BoundConnectorHandle,
  Connector,
  DefectHandler,
  EngineDispatch,
  HeadDecision,
  Header,
  InFlightTracker,
  Method,
  Protocol,
  Request,
  RequestBodyException,
  RequestHead,
  Response,
  Routes,
  Scheme,
  URL,
  Version,
}

final class H2Transport[Ctx](
  routes: Routes[Ctx],
  context: Context[Ctx],
  connector: Connector,
  defectHandler: DefectHandler,
) {
  private val dispatch = new EngineDispatch(
    routes,
    context,
    defectHandler,
    connector.trustedProxy,
    connector.responseCompression,
    connector.requestDecompression,
    connector.maxRequestBodySize,
  )

  private val activeConnections     = metric.upDownCounter("http.connections.active")
  private val activeConnectionCount = new AtomicLong(0L)
  private val logger                =
    LoggerProvider.builder.addLogRecordProcessor(new ConsoleLogRecordProcessor).build().get("zio.http.h2.H2Transport")

  // Live connections owned by this transport: drainAll/closeAll iterate this
  // registry. Entries are added on accept and removed when run() returns.
  private val connections  = ConcurrentHashMap.newKeySet[H2Connection]()
  private val draining     = new AtomicBoolean(false)
  private val forceClosing = new AtomicBoolean(false)
  private val inFlight     = new InFlightTracker()

  private val http2Config = connector.protocol match {
    case Protocol.H1C()          => throw new UnsupportedOperationException("H2 transport cannot serve HTTP/1.1")
    case Protocol.H1(_)          => throw new UnsupportedOperationException("H2 transport cannot serve HTTP/1.1")
    case Protocol.H2C(http2)     => http2
    case Protocol.H1H2C(http2)   => http2
    case Protocol.H2(_, http2)   => http2
    case Protocol.H1H2(_, http2) => http2
    case Protocol.H3(_, _, _)    => throw new UnsupportedOperationException("H3/QUIC is not implemented yet")
  }

  // Single source for the wire SETTINGS payload: validated eagerly so an
  // invalid Http2Config fails fast at transport construction, before bind.
  private val localSettings: List[Setting] = H2Connection.settingsFor(http2Config)

  def start(): BoundConnectorHandle =
    connector.bind match {
      case BindAddress.Tcp(host, port) =>
        val listener = new TcpListener(
          host,
          port,
          tlsConfig,
          conn => serveAccepted(conn),
        )
        val bound    = listener.start()
        BoundConnectorHandle(
          BoundConnector(BoundAddress.Tcp(bound.host, bound.port), connector.protocol),
          () => {
            try closeAll()
            finally bound.close()
          },
          bound.isRunning,
          bound.stopAccepting,
          () => drainAll(),
          timeout => awaitQuiescent(timeout),
        )
      case BindAddress.Unix(path)      =>
        throw new UnsupportedOperationException("Unix domain sockets are not implemented yet: " + path)
    }

  /** Block up to `timeout` for in-flight connections to settle. */
  def awaitQuiescent(timeout: Duration): Boolean = inFlight.awaitEmpty(timeout)

  /**
   * Graceful drain of every owned connection: each emits GOAWAY(NO_ERROR) with
   * the real highest processed stream id and closes once quiescent. Best-effort
   * per connection; connections accepted during drain are drained immediately.
   */
  def drainAll(): Unit = {
    draining.set(true)
    val iterator = connections.iterator()
    while (iterator.hasNext) {
      try iterator.next().drain()
      catch { case NonFatal(_) => () }
    }
  }

  /**
   * Force-close of every owned connection: parked flow and frame waiters fail
   * fast instead of parking to their deadlines. Best-effort per connection;
   * connections accepted during force-close are closed immediately.
   */
  def closeAll(): Unit = {
    forceClosing.set(true)
    val iterator = connections.iterator()
    while (iterator.hasNext) {
      try iterator.next().closeNow()
      catch { case NonFatal(_) => () }
    }
  }

  private def tlsConfig =
    connector.protocol match {
      case Protocol.H1C()        => throw new UnsupportedOperationException("H2 transport cannot serve HTTP/1.1")
      case Protocol.H1(_)        => throw new UnsupportedOperationException("H2 transport cannot serve HTTP/1.1")
      case Protocol.H2C(_)       => None
      case Protocol.H1H2C(_)     => None
      case Protocol.H2(tls, _)   => Some(tls)
      case Protocol.H1H2(tls, _) => Some(tls)
      case Protocol.H3(_, _, _)  => None
    }

  /**
   * Serve one accepted connection. Over TLS the negotiated ALPN must be exactly
   * `h2`: a wrong or absent ALPN returns before any byte reaches the H2 frame
   * decoder, and the listener closes the socket. Cleartext H2C has no ALPN and
   * passes straight through.
   */
  private[http] def serveAccepted(conn: AcceptedConnection): Unit = {
    if (conn.secure && conn.negotiatedAlpn != Some("h2")) return
    val input                    = conn.input
    val output                   = conn.output
    val peer                     = conn.peer
    var connection: H2Connection = null
    inFlight.enter()
    activeConnectionCount.incrementAndGet()
    activeConnections.add(1L, "protocol" -> protocolName)
    try {
      val flowController =
        new FlowController(H2Settings.DefaultInitialWindowSize.toInt, http2Config.initialWindowSize)
      val hpackCodec     = new HpackCodec()
      // Trust inputs (peer IP literal, mTLS cert presence) are
      // connection-stable: decide once per connection so the
      // per-request path never re-parses the peer IP.
      val peerTrusted    = dispatch.isPeerTrusted(peer)
      connection = new H2Connection(
        input = input,
        output = output,
        maxConcurrentStreams = http2Config.maxConcurrentStreams,
        flowController = flowController,
        hpackCodec = hpackCodec,
        localSettings = Some(localSettings),
        maxHeaderListSize = http2Config.maxHeaderListSize,
        idleTimeoutMs = H2ConnectionControl.idleTimeoutMs(connector),
        requestTimeoutMs = connector.requestTimeoutMs,
        headerTimeoutMs = connector.headerTimeoutMs,
        readBufferSize = connector.readBufferBytes,
      )
      connections.add(connection)
      if (forceClosing.get()) connection.closeNow()
      else if (draining.get()) connection.drain()
      connection.run(stream => handleStream(stream, flowController, hpackCodec, connection, peer, peerTrusted))
    } catch {
      case e: Throwable =>
        logger.error(
          "H2 connection error",
          "protocol"      -> AttributeValue.StringValue(protocolName),
          "error_type"    -> AttributeValue.StringValue(e.getClass.getSimpleName),
          "error_message" -> AttributeValue.StringValue(Option(e.getMessage).getOrElse("")),
          "stacktrace"    -> AttributeValue.StringValue(stackTraceToString(e)),
        )
    } finally {
      if (connection != null) connections.remove(connection)
      inFlight.exit()
      activeConnectionCount.decrementAndGet()
      activeConnections.add(-1L, "protocol" -> protocolName)
    }
  }

  private def handleStream(
    stream: MuxStream[Int, H2Frame, H2Frame],
    flowController: FlowController,
    hpackCodec: HpackCodec,
    connection: H2Connection,
    peer: PeerInfo,
    peerTrusted: Boolean,
  ): Unit = {
    // Request timeout lives on the connection's control plane: RST_STREAM
    // (CANCEL) fires from a Loom virtual thread if the handler overruns.
    // handleStream itself already runs on a per-stream virtual thread, so no
    // ZIO fiber ever blocks here.
    val requestTimer            = connection.connectionControl.startRequestTimer(stream.id)
    // Body-completion (time-to-complete) deadline, measured from stream start:
    // total elapsed time is enforced, not just the gap between frames, so a
    // drip that keeps moving but too slowly still times out. Enforced both by
    // a virtual-thread timer (shared H2ConnectionControl path, never ZIO
    // fibers) and by polling checks in awaitFrame: the timer covers a fully
    // stalled peer, the polls cover a slow-but-moving drip. Expiry resets the
    // stream with RST_STREAM(CANCEL).
    //
    // Fused off path: when the body timeout is disabled there is no clock
    // read, no AtomicBoolean, and no timer thread — the deadline stays the
    // far-future sentinel (see bodyDeadlineNanos) and awaitFrame skips its
    // per-iteration nanoTime check for it. The VirtualTimerFuture path below
    // is unchanged when enabled.
    val bodyTimeoutEnabled      = connector.bodyTimeoutMs > 0L
    val streamStartNanos        = if (bodyTimeoutEnabled) System.nanoTime() else 0L
    val bodyDone: AtomicBoolean =
      if (bodyTimeoutEnabled) new AtomicBoolean(false) else null
    val bodyTimer               =
      if (bodyTimeoutEnabled)
        connection.connectionControl.scheduleTimeoutRst(
          stream.id,
          connector.bodyTimeoutMs,
          H2Error.Code.CANCEL,
          () => !bodyDone.get() && !connection.peerEnded(stream.id),
        )
      else null
    var cursor: H2RequestBody   = null
    var body: Body              = Body.empty
    try {
      val requestFrame = awaitHeaders(stream, connection)
      val decoded      = decodeRequestHead(stream, connection, peer, peerTrusted)
      val routed       = dispatch.decideHead(decoded.head)
      // The route may narrow the connector cap for every body on this route;
      // the effective limit is always the smaller of the two.
      val routeLimit   = routed match {
        case HeadDecision.Serve(route, _) => route.bodyLimitBytes
        case _                            => None
      }
      val isServe      = routed.isInstanceOf[HeadDecision.Serve[?]]
      val bodyLimit    = BodyDeliveryPolicy.effectiveLimit(connector, routeLimit)
      val deadline     = bodyDeadlineNanos(streamStartNanos)
      val declared     = decoded.declaredLength

      // Declared over the effective limit or malformed content-length resets
      // the stream immediately at the head; closed-stream DATA frames arriving
      // afterwards are dropped and credited by the reader.
      validateDeclaredLength(stream, connection, declared, bodyLimit)

      val prefetch                     =
        BodyDeliveryPolicy.shouldPrefetch(
          connector = connector,
          bodyLimit = bodyLimit,
          routeMatched = isServe,
          hasBody = !requestFrame.endStream,
          declaredLength = declared,
        )
      val streaming                    = !requestFrame.endStream && !prefetch
      val declaredOption: Option[Long] =
        if (declared == Long.MinValue) None else Some(declared)

      if (prefetch) {
        flowController.markBuffered(stream.id)
        emitDequeuedCredit(flowController, connection, stream.id, allowStreamCredit = false)
      }

      def bodyReader(onEnd: () => Unit): H2RequestBody =
        new H2RequestBody(
          streamId = stream.id,
          declaredLength = declared,
          maxBytes = bodyLimit,
          flowController = flowController,
          pullFrame = () => awaitFrame(stream, connection, deadline),
          pollNext = () => pollFrame(stream),
          reset = code => resetStream(stream, connection, code),
          emitCredit = allowStreamCredit =>
            emitDequeuedCredit(flowController, connection, stream.id, allowStreamCredit),
          onBodyEnd = onEnd,
        )

      cursor = if (streaming) {
        flowController.markStreaming(stream.id)
        flowController.claimStreamingConnectionCredit(stream.id)
        emitDequeuedCredit(flowController, connection, stream.id, allowStreamCredit = false)
        bodyReader(() => if (bodyDone != null) bodyDone.set(true))
      } else null

      body = if (requestFrame.endStream) {
        checkEmptyBodyLength(stream, connection, declared)
        if (declared != Long.MinValue) BodyStream.emptyDeclared(declared) else Body.empty
      } else if (cursor != null) BodyStream.streamed(() => cursor.next(), declaredOption)
      else {
        val chunk = bodyReader(() => ()).readAll()
        BodyStream.prefetched(chunk)
      }
      val request         = requestFrom(decoded, body)
      // Prefetched/empty bodies are complete here; a streamed body completes
      // when its cursor reaches END_STREAM (or the response-first reset below).
      if (cursor == null) {
        if (bodyDone != null) bodyDone.set(true)
        if (bodyTimer != null) bodyTimer.cancel(true)
      }
      val response        =
        if (!connector.requestTelemetry) dispatch.dispatch(request, routed)
        else
          dispatch.instrumentResponse(request, protocolName, () => activeConnectionCount.get())(
            dispatch.dispatch(request, routed),
          )
      // Response-first disposition (RFC 9113 section 8.1): when the handler
      // returned before the peer's END_STREAM, answer with the complete response
      // and then cancel the rest of the upload with RST_STREAM(NO_ERROR).
      // Forwarding `request.body` as the response body is the exception: the
      // response writer consumes the live body, so the upload is not cancelled.
      val forwardingBody  = cursor != null && (BodyForwarding.rootOf(response.body) eq body)
      val cancelRemaining = cursor != null && !cursor.isEnded && !forwardingBody
      if (cancelRemaining) {
        if (bodyDone != null) bodyDone.set(true)
        if (bodyTimer != null) bodyTimer.cancel(true)
      }
      sendResponse(stream, request.method, response, flowController, hpackCodec, connection)
      if (!stream.isClosed && (cancelRemaining || (forwardingBody && !cursor.isEnded))) {
        resetStream(stream, connection, H2Error.Code.NO_ERROR)
      }
    } catch {
      case failure: RequestBodyException =>
        // A cursor failure has already reset the stream; a failure raised by
        // the handler/awaitHeaders/prefetch path might not have, so ensure the
        // stream cannot stay half-open silently.
        resetForBodyFailure(stream, connection, failure)
      case ResponseAborted               =>
        () // Response HEADERS already on the wire and RST_STREAM already sent
      // (see StreamSender): an error response now would emit a second HEADERS
      // block and corrupt the peer's HPACK dynamic table. Fall through to the
      // `finally` (request-timer cancel, flow deregistration).
      case e: Throwable if EngineDispatch.bodyFailure(e) ne null =>
        // A transformed body (gzip/deflate decompression or response
        // compression) may surface the public failure wrapped by the stream
        // runtime; unwrap it so the stream resets with the same per-stream
        // code and the connection survives.
        resetForBodyFailure(stream, connection, EngineDispatch.bodyFailure(e))
      case e: Throwable                                          =>
        if (bodyDone != null) bodyDone.set(true)
        if (bodyTimer != null) bodyTimer.cancel(true)
        logger.error(
          "H2 stream error",
          "stream_id"     -> AttributeValue.LongValue(stream.id.toLong),
          "error_type"    -> AttributeValue.StringValue(e.getClass.getSimpleName),
          "error_message" -> AttributeValue.StringValue(Option(e.getMessage).getOrElse("")),
          "stacktrace"    -> AttributeValue.StringValue(stackTraceToString(e)),
        )
        // The failure above may already have reset the stream (over-cap
        // RST_STREAM, length-mismatch PROTOCOL_ERROR): a HEADERS frame on a
        // reset stream is a connection error (STREAM_CLOSED) for the peer, so
        // the best-effort 500 goes out only while the stream is still open.
        // Genuine handler errors never reset, so the 500 path for live
        // streams is unchanged.
        if (!stream.isClosed) {
          try {
            sendResponse(stream, Method.GET, Response.internalServerError, flowController, hpackCodec, connection)
          } catch {
            case _: Throwable => () // Best effort: if error response also fails, give up silently
          }
          if (cursor != null && !cursor.isEnded && !stream.isClosed) {
            try resetStream(stream, connection, H2Error.Code.NO_ERROR)
            catch { case _: Throwable => () }
          }
        }
    } finally {
      if (bodyDone != null) bodyDone.set(true)
      if (bodyTimer != null) bodyTimer.cancel(true)
      requestTimer.cancel(true)
      releaseStream(flowController, connection, stream.id)
      val _ = connection.takeDecodedRequestHeaders(stream.id)
    }
  }

  private def awaitHeaders(stream: MuxStream[Int, H2Frame, H2Frame], connection: H2Connection): Headers =
    awaitFrame(stream, connection, Long.MaxValue) match {
      case headers: Headers => headers
      case other            =>
        resetStream(stream, connection, H2Error.Code.PROTOCOL_ERROR)
        throw RequestBodyException.Malformed("Expected HTTP/2 HEADERS frame but received: " + other)
    }

  /**
   * Decodes the request head that routing needs, before any body byte is read:
   * pseudo-headers, request headers, declared `content-length`, the proxy view,
   * and the routing URL. The proxy rewrite is applied only when the `Request`
   * is materialised, so routing always sees the wire path exactly like H1.
   */
  private def decodeRequestHead(
    stream: MuxStream[Int, H2Frame, H2Frame],
    connection: H2Connection,
    peer: PeerInfo,
    peerTrusted: Boolean,
  ): H2Transport.DecodedHead = {
    // Decoded on the reader thread in wire order (see H2Connection.takeDecodedRequestHeaders);
    // decoding here would desync the shared decoder across concurrent streams (RFC 7541 2.3.2).
    val decodedHeaders = connection.takeDecodedRequestHeaders(stream.id)
    if (decodedHeaders == null)
      throw RequestBodyException.Aborted(
        "HTTP/2 stream " + stream.id + " was reset before its request headers could be dispatched",
      )
    val pseudoHeaders  = collectPseudoHeaders(decodedHeaders)
    val httpHeaders    = buildRequestHeaders(decodedHeaders, pseudoHeaders.authority)
    val declaredLength = declaredContentLength(httpHeaders)
    val proxy          = dispatch.resolveProxy(httpHeaders, peer, peerTrusted)
    H2Transport.DecodedHead(
      RequestHead(
        method = parseMethod(pseudoHeaders.method),
        url = parseUrl(
          pseudoHeaders.path,
          pseudoHeaders.scheme,
          pseudoHeaders.authority,
        ),
        headers = httpHeaders,
        version = Version.`HTTP/2.0`,
      ),
      declaredLength,
      proxy,
    )
  }

  private def requestFrom(decoded: H2Transport.DecodedHead, body: Body): Request =
    Request(
      method = decoded.head.method,
      url = dispatch.applyProxyUrl(decoded.head.url, decoded.proxy),
      headers = decoded.proxy.headers,
      body = body,
      version = decoded.head.version,
    )

  /**
   * Writes the response for one stream.
   *
   * Machine effects on this path: `EndStream` is the only H2 outbound effect
   * the machine produces (its local half has no outbound input, so `onLocalEnd`
   * emits nothing), and it is applied where the transport already decided it -
   * the response HEADERS frame finishes a bodyless response, otherwise the last
   * DATA frame does, and both are mirrored by
   * `H2Connection.markLocalFrameWrite` feeding `onLocalEnd` as the frame
   * reaches the wire. The writes themselves stay here, on this stream's thread,
   * under the connection write lock. `Respond` and `Trailers` are H1-only
   * effects (an H2 response comes from the real `Response`, and this transport
   * has no response-trailer path), so nothing here consumes them.
   *
   * The read side keeps deciding body completion from the frame it just
   * dequeued (`data.endStream`/`headers.endStream`), never from the machine's
   * derived remote half: the connection's reader thread feeds the machine ahead
   * of this handler (it must, to signal the remote half before the frame is
   * queued), so the stream-wide phase may already account for a later frame. A
   * stream-wide flag cannot identify the single terminal frame.
   */
  private def sendResponse(
    stream: MuxStream[Int, H2Frame, H2Frame],
    requestMethod: Method,
    response: Response,
    flowController: FlowController,
    hpackCodec: HpackCodec,
    connection: H2Connection,
  ): Unit = {
    // HEAD responses never carry a body (RFC 9110 9.3.2): headers close the stream.
    if (requestMethod == Method.HEAD) {
      val responseHeaders = buildResponseHeaders(response, -1L, bodyIsEmpty = true)
      writeResponseHeaders(stream, hpackCodec, connection, responseHeaders, endStream = true)
      return
    }
    // Fast path: the body is already materialized (knownChunk) — framing it
    // costs no collection. Slow path: pull the stream chunk-by-chunk so an
    // unbounded body never lands on the heap at once (Todo 6). Both paths run
    // on this stream's Loom virtual thread; FlowController parks it on a
    // Condition under backpressure, so no ZIO fiber ever blocks here.
    response.body.toStream.knownChunk match {
      case Some(chunk) => sendKnownBody(stream, response, chunk, flowController, hpackCodec, connection)
      case None        => sendStreamedBody(stream, response, flowController, hpackCodec, connection)
    }
  }

  private def sendKnownBody(
    stream: MuxStream[Int, H2Frame, H2Frame],
    response: Response,
    body: Chunk[Byte],
    flowController: FlowController,
    hpackCodec: HpackCodec,
    connection: H2Connection,
  ): Unit = {
    probeStreamOpen(stream)
    val bodyIsEmpty     = body.isEmpty
    val responseHeaders = buildResponseHeaders(response, body.length.toLong, bodyIsEmpty)
    writeResponseHeaders(stream, hpackCodec, connection, responseHeaders, endStream = bodyIsEmpty)

    if (!bodyIsEmpty) {
      val sender = new StreamSender(stream, flowController, connection)
      try {
        val chunks = chunkBody(body, http2Config.maxFrameSize)
        var index  = 0
        while (index < chunks.length) {
          sender.send(chunks(index), endStream = index == chunks.length - 1)
          index += 1
        }
      } catch {
        case _: H2Transport.Aborted => throw ResponseAborted
      }
    }
  }

  /**
   * Streams a body whose chunk is not materialized: pulls
   * `body.toStream.chunked(maxFrameSize)` and writes each chunk as a DATA frame
   * gated by `FlowController.consumeSendWindow`. Only one maxFrameSize chunk is
   * ever in flight, so a 10MB (or unbounded) body streams in ~16KB of heap.
   * Bodies with a known length advertise Content-Length; unknown lengths stream
   * until the terminal END_STREAM with no Content-Length.
   *
   * Latency-sensitive `text/event-stream` bodies take the per-event flush path
   * instead (see `sendSseFrames`); everything else flows through `chunked`
   * here.
   *
   * jvm-perf notes: the per-chunk callback captures only stable references (no
   * `*Ref` mutable capture, no boxing — lengths stay primitive `Int`), the hot
   * calls are monomorphic (`final FlowController`, one `MuxStream` impl), and
   * backpressure parks on a Condition (no spin).
   */
  private def sendStreamedBody(
    stream: MuxStream[Int, H2Frame, H2Frame],
    response: Response,
    flowController: FlowController,
    hpackCodec: HpackCodec,
    connection: H2Connection,
  ): Unit = {
    probeStreamOpen(stream)
    val frameSize       = Math.max(1, http2Config.maxFrameSize)
    // Use the remaining framed length for a one-shot request-origin stream: once
    // a consumer has claimed it, forwarding the same body yields no bytes.
    val knownLength     =
      response.body.stream match {
        case requestStream: RequestBodyChunkStream => requestStream.framedLength
        case _                                     => response.body.length.toOption
      }
    // A zero known length with no known chunk closes on HEADERS like an empty body.
    val bodyIsEmpty     = knownLength.contains(0L)
    val responseHeaders =
      buildResponseHeaders(response, if (bodyIsEmpty) -1L else knownLength.getOrElse(-1L), bodyIsEmpty = bodyIsEmpty)
    writeResponseHeaders(stream, hpackCodec, connection, responseHeaders, endStream = bodyIsEmpty)
    if (bodyIsEmpty) return

    val sender = new StreamSender(stream, flowController, connection)
    try {
      if (isEventStream(response)) {
        // Todo 9: latency-sensitive SSE path — per-event flush (see sendSseFrames).
        sendSseFrames(response, sender, frameSize)
        sender.send(Chunk.empty[Byte], endStream = true)
      } else {
        response.body.toStream.chunked(frameSize).runForeach { chunk =>
          // chunked never emits empties, but a defensive skip keeps the
          // flow-control accounting (consumeSendWindow is a no-op on 0 anyway)
          // and the wire trace free of zero-length DATA frames.
          if (!chunk.isEmpty) sender.send(chunk, endStream = false)
        } match {
          case Right(())        => sender.send(Chunk.empty[Byte], endStream = true)
          case Left(impossible) => throw impossible
        }
      }
    } catch {
      case _: H2Transport.Aborted => throw ResponseAborted
    }
  }

  /**
   * Todo 9: latency-sensitive `text/event-stream` send path.
   *
   * SSE carries inter-message delay as its payload contract: each event must
   * hit the wire promptly. The accumulate-to-`maxFrameSize` `chunked` traversal
   * used for throughput-oriented bodies would hold small events until a full
   * frame accumulates (or the stream ends), destroying the delay — and the
   * stream API offers no non-blocking readiness probe that would let a consumer
   * flush promptly (`readable()` is optimistic on compute-backed readers, so
   * `readUpToN` degrades to blocking `readN`).
   *
   * Instead frame on the media type's own self-delimiting unit: an SSE message
   * ends at a blank line, so bytes accumulate only until the terminator (or
   * `maxFrameSize`, for events larger than a frame) and flush as one DATA frame
   * per event. Within an event the producer pulls are pure compute (no sleep —
   * the delay sits strictly *between* events), so each event's bytes arrive
   * back-to-back and flush immediately, while the next pull parks in the
   * inter-message delay. No timing assumption, no extra thread, no timeout
   * tuning: framing follows the bytes, and delay preservation falls out of the
   * producer's pacing. A body that never emits a blank line still flushes every
   * full frame, so framing degrades to `chunked`-like behavior instead of
   * stalling or growing without bound.
   *
   * Flow-gating (`consumeSendWindow` per frame), abort/RST mapping (via
   * `StreamSender`, whose `Aborted` control exception propagates through
   * `runForeach` exactly as on the `chunked` path), and the terminal empty
   * END_STREAM match `sendStreamedBody` exactly; only the grouping strategy
   * differs. Throughput bodies keep the `chunked` path untouched.
   *
   * jvm-perf notes: per-byte `runForeach` boxes on this lane only (SSE is
   * latency-oriented, not the bulk path); at most one frame is ever buffered,
   * so unbounded event streams still stream in ~16KB of heap.
   */
  private def sendSseFrames(response: Response, sender: StreamSender, frameSize: Int): Unit = {
    var builder        = Chunk.newBuilder[Byte]
    var buffered       = 0
    var lineHasContent = false
    response.body.toStream.runForeach { byte =>
      builder += byte
      buffered += 1
      if (byte == '\n'.toByte) {
        if (!lineHasContent) {
          sender.send(builder.result(), endStream = false)
          builder = Chunk.newBuilder[Byte]
          buffered = 0
        }
        lineHasContent = false
      } else if (byte != '\r'.toByte) lineHasContent = true
      if (buffered >= frameSize) {
        sender.send(builder.result(), endStream = false)
        builder = Chunk.newBuilder[Byte]
        buffered = 0
      }
    } match {
      case Right(())        =>
        // Well-formed event streams end on a blank line (nothing buffered);
        // flush any unterminated tail rather than dropping it. The caller
        // still closes with the terminal empty END_STREAM.
        if (buffered > 0) sender.send(builder.result(), endStream = false)
      case Left(impossible) => throw impossible
    }
  }

  /** True when the response carries a streamed `text/event-stream` body. */
  private def isEventStream(response: Response): Boolean = {
    val headers = response.headers.toList
    var index   = 0
    var found   = false
    while (index < headers.length && !found) {
      val header = headers(index)
      if (
        header._1.equalsIgnoreCase(Header.ContentType.name) &&
        header._2.toLowerCase(java.util.Locale.ROOT).contains("text/event-stream")
      ) found = true
      index += 1
    }
    found
  }

  /**
   * Sends one DATA frame under flow control, converting any post-headers
   * failure into a [[H2Transport.Aborted]] control exception (the caller maps
   * that to [[ResponseAborted]] so `handleStream` skips its error-response
   * attempt: response HEADERS are already on the wire, so a second HEADERS
   * block would corrupt the peer's HPACK dynamic table). Idempotent: the first
   * abort wins, later failures are silent.
   *
   * A stream that is already closed, reset, or deregistered (peer RST/close,
   * `StreamClosed`, `StreamCancelled`, `NoSuchElementException`) aborts quietly
   * with no RST echo. A genuine window-overflow violation
   * ([[FlowController.FlowControlException]], RFC 9113 section 6.9.1) resets
   * with FLOW_CONTROL_ERROR; a bounded flow-control wait expiring
   * ([[FlowController.FlowControlTimeout]], a local abort rather than a peer
   * violation) and other send failures reset with CANCEL. Resets go through the
   * single `H2ConnectionControl.sendRstStream` site; no duplicate RST machinery
   * lives here.
   */
  private final class StreamSender(
    stream: MuxStream[Int, H2Frame, H2Frame],
    flowController: FlowController,
    connection: H2Connection,
  ) {
    private val aborted = new AtomicBoolean(false)

    def send(chunk: Chunk[Byte], endStream: Boolean): Unit =
      try {
        // A remotely-reset (or torn-down) stream must not consume window or
        // queue doomed DATA: abort promptly instead of waiting for a send
        // failure. Both checks are single volatile reads (isClosed). A peer
        // reset already ended the stream: no RST echo is owed.
        if (stream.isClosed) throw new H2Transport.Aborted
        if (chunk.isEmpty) {
          // An empty final chunk is a legal END_STREAM marker; no window needed.
          connection.writeDataFrame(stream, Data(stream.id, chunk, endStream = endStream))
          // A local END_STREAM legitimately moves a remotely-half-closed stream
          // to CLOSED; only a non-terminal frame closing means the peer reset
          // us, in which case abort without echoing an RST.
          if (!endStream && stream.isClosed) throw new H2Transport.Aborted
        } else {
          var offset = 0
          val total  = chunk.length
          while (offset < total) {
            if (stream.isClosed) throw new H2Transport.Aborted
            // RFC 9113 6.5.2: the peer's SETTINGS_INITIAL_WINDOW_SIZE bounds the
            // largest DATA frame its stream window can ever accept. Slice to it
            // so a peer advertising a window below maxFrameSize still receives
            // legal frames instead of parking the sender forever. Read per
            // piece: a mid-stream SETTINGS frame can change the cap.
            val cap      =
              if (flowController.peerAdvertisedInitialWindow)
                math.max(1, math.min(http2Config.maxFrameSize, flowController.sendInitialWindowSize))
              else http2Config.maxFrameSize
            val pieceLen = math.min(cap, total - offset)
            val last     = offset + pieceLen == total
            flowController.consumeSendWindow(stream.id, pieceLen, http2Config.sendWindowTimeoutMs)
            val piece    = if (offset == 0 && pieceLen == total) chunk else chunk.slice(offset, offset + pieceLen)
            connection.writeDataFrame(stream, Data(stream.id, piece, endStream = endStream && last))
            if (!(endStream && last) && stream.isClosed) throw new H2Transport.Aborted
            offset += pieceLen
          }
        }
      } catch {
        case error: H2Transport.Aborted             => throw error
        case _: H2Connection.StreamClosed           =>
          throw new H2Transport.Aborted
        case _: FlowController.StreamCancelled      =>
          throw new H2Transport.Aborted
        case _: NoSuchElementException              =>
          throw new H2Transport.Aborted
        case _: FlowController.FlowControlException =>
          abort(H2Error.Code.FLOW_CONTROL_ERROR)
          throw new H2Transport.Aborted
        case _: FlowController.FlowControlTimeout   =>
          abort()
          throw new H2Transport.Aborted
        case NonFatal(_)                            =>
          abort()
          throw new H2Transport.Aborted
      }

    private def abort(): Unit = abort(H2Error.Code.CANCEL)

    private def abort(errorCode: H2Error.Code): Unit =
      if (aborted.compareAndSet(false, true)) {
        try connection.sendReset(stream.id, errorCode)
        catch {
          case NonFatal(_) => ()
        }
      }
  }

  /**
   * Control-flow marker: the response started (HEADERS on the wire) and then
   * aborted with RST_STREAM already sent. `handleStream` must not attempt an
   * error response and just runs its `finally` (request-timer cancel, flow
   * deregistration). Stackless: this is routine control flow, not a defect.
   */
  private object ResponseAborted extends RuntimeException("HTTP/2 response aborted after headers") {
    override def fillInStackTrace(): Throwable = this
  }

  /**
   * Enforces the declared `content-length` before any body byte is retained,
   * for both the buffered and the streamed path. A declared body over the
   * effective limit is reset immediately with `FLOW_CONTROL_ERROR` (no drain;
   * trailing DATA is credited on the closed-stream path); a malformed or
   * conflicting (`-1`) length resets with `PROTOCOL_ERROR`. Both surface as
   * public [[RequestBodyException]] values.
   */
  private def validateDeclaredLength(
    stream: MuxStream[Int, H2Frame, H2Frame],
    connection: H2Connection,
    declaredLength: Long,
    maxBytes: Long,
  ): Unit = {
    if (declaredLength != Long.MinValue) {
      if (declaredLength > maxBytes) {
        // Declared over the effective limit: reset immediately. Any trailing
        // DATA the peer already put on the wire is dropped and credited by the
        // closed-stream data path, so no drain is needed before resetting.
        resetStream(stream, connection, H2Error.Code.FLOW_CONTROL_ERROR)
        throw RequestBodyException.TooLarge(maxBytes)
      } else if (declaredLength < 0L) {
        resetStream(stream, connection, H2Error.Code.PROTOCOL_ERROR)
        throw RequestBodyException.Malformed(
          "HTTP/2 request body on stream " + stream.id + " has an invalid content-length " + declaredLength,
        )
      }
    }
  }

  /**
   * Emits the credit owed by **one dequeue batch**: at most one per-stream
   * WINDOW_UPDATE and one connection-level WINDOW_UPDATE, written together
   * under the connection write lock and flushed once (see
   * `H2Connection.writeWindowUpdates`). The bytes themselves were recorded per
   * frame by `FlowController.onDataDequeued`; this is only the wire side.
   *
   * The bound: credit is granted at half a window, so a compliant peer always
   * holds at least `StreamCreditThreshold` bytes of allowance, and a batch is
   * the longest a due increment can wait - the read loop emits at the end of
   * every batch, before it blocks on the queue again. That is what keeps this
   * bound liveness-safe: it coalesces frames, it never withholds a refill.
   *
   * A stream's receive side ends with its END_STREAM: no per-stream
   * WINDOW_UPDATE may follow it, so a batch that carried the terminal frame
   * emits connection credit only. The stream's remaining credit is already in
   * the connection pool, so nothing is lost.
   */
  // (credit bytes are recorded by FlowController delivery/dequeue accounting;
  // this method is only the wire side.)
  private def emitDequeuedCredit(
    flowController: FlowController,
    connection: H2Connection,
    streamId: Int,
    allowStreamCredit: Boolean,
  ): Unit = {
    val streamIncrement     = if (allowStreamCredit) flowController.takeStreamCredit(streamId) else 0
    val connectionIncrement = flowController.takeConnectionCredit()
    if (streamIncrement > 0 || connectionIncrement > 0) {
      val (streamWritten, connectionWritten) =
        connection.writeWindowUpdates(streamId, streamIncrement, connectionIncrement)
      if (streamWritten) flowController.onCreditEmitted(streamId, streamIncrement)
      if (connectionWritten) flowController.onCreditEmitted(0, connectionIncrement)
    }
  }

  /**
   * Deregisters the stream from flow control and flushes the connection-level
   * credit the teardown made due (the stream's received-but-uncredited bytes).
   * Best effort: the connection may already be gone, and this runs in a
   * `finally`, so a write failure must never mask the original outcome.
   */
  private def releaseStream(flowController: FlowController, connection: H2Connection, streamId: Int): Unit = {
    val connectionIncrement =
      try flowController.removeStream(streamId)
      catch {
        case NonFatal(_) => 0
      }
    if (connectionIncrement > 0) {
      try {
        if (connection.writeWindowUpdate(0, connectionIncrement))
          flowController.onCreditEmitted(0, connectionIncrement)
      } catch {
        case NonFatal(_) => ()
      }
    }
  }

  /**
   * Parses the declared request `content-length`, if any. Returns `-1L` when
   * the value is malformed or conflicts across duplicates, so every downstream
   * comparison rejects it with `PROTOCOL_ERROR`; returns `Long.MinValue` when
   * no value is present. Uses a targeted single-name scan (`rawGetAll`,
   * case-insensitive like the old `equalsIgnoreCase` walk) instead of
   * materializing every header with `toList`; duplicate/conflict semantics are
   * unchanged.
   */
  private def declaredContentLength(headers: zio.http.Headers): Long = {
    var result: Long = Long.MinValue
    var conflict     = false
    val values       = headers.rawGetAll(Header.ContentLength.name)
    var index        = 0
    while (index < values.length) {
      values(index).toLongOption match {
        case Some(length) =>
          // Long.MinValue is the absent sentinel and can never be a real
          // length, so a header that parses to it is malformed.
          if (length == Long.MinValue) conflict = true
          else {
            if (result != Long.MinValue && result != length) conflict = true
            result = length
          }
        case None         => conflict = true
      }
      index += 1
    }
    if (conflict) -1L
    else result
  }

  private def checkEmptyBodyLength(
    stream: MuxStream[Int, H2Frame, H2Frame],
    connection: H2Connection,
    declaredLength: Long,
  ): Unit =
    if (declaredLength != Long.MinValue && declaredLength != 0L) {
      resetStream(stream, connection, H2Error.Code.PROTOCOL_ERROR)
      throw RequestBodyException.Malformed(
        "HTTP/2 request body on stream " + stream.id + " declared content-length " + declaredLength + " but received 0 bytes",
      )
    }

  /**
   * Re-check-at-send probe before the first wire write of a response: the
   * body/request timer may have fired (RST already on the wire) between
   * body-read completion and this send. Never emit HEADERS/DATA on a reset
   * stream — a HEADERS on a reset stream is a connection error (STREAM_CLOSED)
   * for the peer. Complements `StreamSender`'s per-send `isClosed` guard, which
   * covers every DATA frame including the first. The RST is already sent, so
   * aborting maps to `ResponseAborted` and skips the error response in
   * `handleStream`.
   */
  private def probeStreamOpen(stream: MuxStream[Int, H2Frame, H2Frame]): Unit =
    if (stream.isClosed) throw ResponseAborted

  /**
   * Maps a public request-body failure to its per-stream reset code and resets
   * the stream if it is still open. Used for direct cursor failures and for
   * transformed-body failures surfaced while pulling a decompressed body.
   */
  private def resetForBodyFailure(
    stream: MuxStream[Int, H2Frame, H2Frame],
    connection: H2Connection,
    failure: RequestBodyException,
  ): Unit =
    if (!stream.isClosed) {
      val code = failure match {
        case _: RequestBodyException.TooLarge  => H2Error.Code.FLOW_CONTROL_ERROR
        case _: RequestBodyException.Aborted   => H2Error.Code.CANCEL
        case _: RequestBodyException.Malformed => H2Error.Code.PROTOCOL_ERROR
      }
      resetStream(stream, connection, code)
    }

  /**
   * Resets `stream` with `errorCode` through the single upstream send site
   * (`H2ConnectionControl.sendRstStream`, shared with the response abort and
   * timer paths), which writes the RST_STREAM frame directly under the
   * connection write lock and cancels the mux entry — so the failure stays
   * per-stream and the connection survives for sibling streams. Best-effort: if
   * the peer already reset the stream there is nobody left to notify, so a send
   * failure is swallowed and the caller still throws the underlying bound
   * violation.
   */
  private def resetStream(
    stream: MuxStream[Int, H2Frame, H2Frame],
    connection: H2Connection,
    errorCode: H2Error.Code,
  ): Unit =
    try connection.sendReset(stream.id, errorCode)
    catch {
      case NonFatal(_) => ()
    }

  /**
   * Non-blocking dequeue of the next frame already queued for the stream, or
   * `MuxEmpty` when the queue is momentarily empty. This is the batch boundary
   * of the request-body read loop: everything pollable is consumed before
   * credit is emitted, so one WINDOW_UPDATE covers the whole batch.
   */
  private def pollFrame(stream: MuxStream[Int, H2Frame, H2Frame]): H2Frame | MuxEmpty =
    stream.receive() match {
      case frame: H2Frame  => frame
      case MuxEmpty        => MuxEmpty
      case error: MuxError => throw RequestBodyException.Aborted("HTTP/2 stream receive failed: " + error)
    }

  private def awaitFrame(
    stream: MuxStream[Int, H2Frame, H2Frame],
    connection: H2Connection,
    deadlineNanos: Long,
  ): H2Frame = {
    var frame: H2Frame = null
    while (frame == null) {
      // Fused off path: the far-future sentinel means timeouts are disabled,
      // so skip the per-iteration nanoTime read entirely.
      if (deadlineNanos != Long.MaxValue && System.nanoTime() > deadlineNanos && !connection.peerEnded(stream.id)) {
        // Time-to-complete exceeded: reset with CANCEL on the single shared
        // control path, then surface the timeout (the 500 guard below skips
        // reset streams, so no HEADERS follows the RST). Skipped when the
        // stream is already closed (the virtual-thread timer won the race and
        // its RST is on the wire): never RST a closed stream twice.
        if (!stream.isClosed) resetStream(stream, connection, H2Error.Code.CANCEL)
        throw RequestBodyException.Aborted("HTTP/2 stream " + stream.id + " exceeded body time-to-complete deadline")
      }
      stream.receive() match {
        case next: H2Frame   => frame = next
        case MuxEmpty        => park()
        case error: MuxError => throw RequestBodyException.Aborted("HTTP/2 stream receive failed: " + error)
      }
    }
    frame
  }

  /**
   * Body-completion deadline as absolute nanos, measured from stream start.
   * Non-positive timeouts disable (far-future deadline, never hit).
   */
  private def bodyDeadlineNanos(streamStartNanos: Long): Long =
    if (connector.bodyTimeoutMs <= 0L) Long.MaxValue
    else streamStartNanos + connector.bodyTimeoutMs * 1000000L

  private def collectPseudoHeaders(headers: List[HeaderField]): H2Transport.PseudoHeaders = {
    var method: String    = null
    var path: String      = null
    var scheme: String    = null
    var authority: String = null

    val iterator = headers.iterator
    while (iterator.hasNext) {
      val header = iterator.next()
      header.name match {
        case ":method"    => method = header.value
        case ":path"      => path = header.value
        case ":scheme"    => scheme = header.value
        case ":authority" => authority = header.value
        case _            => ()
      }
    }

    if (method == null || path == null)
      throw new IllegalStateException("HTTP/2 request is missing required pseudo-headers")

    H2Transport.PseudoHeaders(method, path, scheme, authority)
  }

  private def buildRequestHeaders(headers: List[HeaderField], authority: String): zio.http.Headers = {
    val builder  = zio.http.HeadersBuilder.make(headers.length + (if (authority == null) 0 else 1))
    val iterator = headers.iterator

    while (iterator.hasNext) {
      val header = iterator.next()
      if (!header.name.startsWith(":")) builder.add(header.name, header.value)
    }

    if (authority != null && !containsHost(headers)) builder.add(Header.Host.name, authority)

    builder.build()
  }

  private def containsHost(headers: List[HeaderField]): Boolean = {
    val iterator = headers.iterator
    var found    = false
    while (iterator.hasNext && !found) {
      found = iterator.next().name == Header.Host.name
    }
    found
  }

  private def parseMethod(name: String): Method =
    Method.fromString(name).getOrElse(throw new IllegalStateException("Unsupported HTTP method: " + name))

  private def parseUrl(pathValue: String, schemeValue: String, authorityValue: String): URL = {
    val parsed     = URL
      .parse(pathValue)
      .getOrElse(throw new IllegalStateException("Invalid HTTP/2 :path pseudo-header: " + pathValue))
    val withScheme =
      if (schemeValue == null) parsed
      else parsed.scheme(Scheme.fromString(schemeValue))

    authorityValue match {
      case null  => withScheme
      case value =>
        Header.Host.parse(value) match {
          case host: Header.Host =>
            val withHost = withScheme.host(host.host)
            val port     = host.port
            if (port.isPresent) withHost.port(port.get) else withHost
          case _                 => withScheme.host(value)
        }
    }
  }

  /**
   * HPACK-encodes and writes the response HEADERS frame to the wire atomically
   * on this thread inside the connection's write lock (see writeHeadersDirect),
   * so the wire-write order matches the encode order of the shared
   * per-connection HPACK encoder. Routing it through the per-stream
   * queue/writer thread instead would let the writer thread's arbitrary drain
   * order reorder header blocks on the wire and corrupt the peer's HPACK
   * dynamic table (RFC 7541 section 2.3.2).
   */
  private def writeResponseHeaders(
    stream: MuxStream[Int, H2Frame, H2Frame],
    hpackCodec: HpackCodec,
    connection: H2Connection,
    responseHeaders: List[HeaderField],
    endStream: Boolean,
  ): Unit =
    try
      connection.writeHeadersDirect(
        stream,
        Headers(
          stream.id,
          hpackCodec.encode(responseHeaders),
          endStream = endStream,
          endHeaders = true,
        ),
      )
    catch {
      case _: H2Connection.StreamClosed => throw ResponseAborted
    }

  private def buildResponseHeaders(
    response: Response,
    contentLength: Long,
    bodyIsEmpty: Boolean,
  ): List[HeaderField] = {
    val builder = List.newBuilder[HeaderField]
    builder += HeaderField(":status", response.status.code.toString)

    val normalizedResponse =
      if (bodyIsEmpty) response
      else if (response.headers.has(Header.ContentLength.name)) response
      else if (contentLength >= 0L) response.addHeader(Header.ContentLength(contentLength))
      else response

    val headers = normalizedResponse.headers.toList
    var index   = 0
    while (index < headers.length) {
      val header = headers(index)
      if (!header._1.startsWith(":")) builder += HeaderField(header._1, header._2)
      index += 1
    }

    builder.result()
  }

  private def chunkBody(body: Chunk[Byte], maxFrameSize: Int): Chunk[Chunk[Byte]] = {
    val frameSize = Math.max(1, maxFrameSize)
    val builder   = Chunk.newBuilder[Chunk[Byte]]
    var offset    = 0
    while (offset < body.length) {
      val remaining = body.length - offset
      val size      = Math.min(frameSize, remaining)
      builder += body.slice(offset, offset + size)
      offset += size
    }
    builder.result()
  }

  private def park(): Unit =
    try Thread.sleep(1L)
    catch {
      case _: InterruptedException => Thread.currentThread().interrupt()
    }

  private def protocolName: String =
    connector.protocol match {
      case Protocol.H1C()       => throw new UnsupportedOperationException("H2 transport cannot serve HTTP/1.1")
      case Protocol.H1(_)       => throw new UnsupportedOperationException("H2 transport cannot serve HTTP/1.1")
      case Protocol.H2C(_)      => "h2c"
      case Protocol.H1H2C(_)    => "h2c"
      case Protocol.H2(_, _)    => "h2"
      case Protocol.H1H2(_, _)  => "h2"
      case Protocol.H3(_, _, _) => "h3"
    }

  private def stackTraceToString(e: Throwable): String = {
    val sw = new java.io.StringWriter()
    e.printStackTrace(new java.io.PrintWriter(sw))
    sw.toString
  }

}

object H2Transport {

  /**
   * The routing view of a request head plus what body materialisation needs:
   * the declared length and the proxy-resolved header/host view. Built before
   * any body byte is read so a streaming route can decide without buffering.
   */
  private final case class DecodedHead(
    head: RequestHead,
    declaredLength: Long,
    proxy: EngineDispatch.ResolvedProxy,
  )

  /**
   * Per-stream abort marker: lives on the companion (static, stable prefix)
   * rather than on the StreamSender instance so `case _: H2Transport.Aborted`
   * type tests compile on both Scala 3 and 2.13 (where a path-dependent
   * `sender.Aborted` test is an "outer reference cannot be checked" error).
   * Stackless: aborts are routine control flow, not defects.
   */
  private final class Aborted extends RuntimeException("HTTP/2 response stream aborted") {
    override def fillInStackTrace(): Throwable = this
  }

  private final case class PseudoHeaders(
    method: String,
    path: String,
    scheme: String,
    authority: String,
  )

  private implicit final class EitherOps[A](private val either: Either[String, A]) extends AnyVal {
    def getOrElse(default: => A): A =
      either match {
        case Right(value) => value
        case Left(_)      => default
      }
  }
}
