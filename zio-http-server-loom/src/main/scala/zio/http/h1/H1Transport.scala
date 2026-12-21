package zio.http.h1

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.telemetry.{AttributeValue, ConsoleLogRecordProcessor, LoggerProvider}

import zio.http.h2.{AcceptedConnection, PeerInfo, TcpListener}

import zio.http.h1.BodyPolicy
import zio.http.stream.Out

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
  Header,
  Headers,
  HeadersBuilder,
  HeadDecision,
  InFlightTracker,
  Method,
  Path,
  Request,
  RequestBodyException,
  RequestHead,
  Response,
  Route,
  Routes,
  Scheme,
  Status,
  URL,
  Version,
}

/**
 * Loom HTTP/1.1 engine: strict codec plus the shared application dispatcher.
 *
 * One [[H1Decoder]] per connection routes from the request head through one
 * shared [[EngineDispatch]]; handlers never parse bytes, but streamed bodies
 * pull de-framed chunks from the decoder through [[H1RequestBody]]. Requests on
 * a connection are served strictly sequentially in wire order (keep-alive);
 * there is no concurrent or out-of-order pipelined execution. Every connection
 * runs on its own Loom virtual thread owned by [[TcpListener]]; blocking reads
 * and writes park that thread, never a ZIO fiber.
 *
 * Request/response confinement: the decoder is per-connection (never shared),
 * the dispatcher holds only the immutable route tree, and [[EngineDispatch]]
 * opens and closes a per-request [[zio.blocks.scope.Scope]]. Cross-connection
 * state is limited to the active-connection counter, the graceful-drain flag,
 * the tracked-connection registry (idle close / force close), and the
 * [[InFlightTracker]] used by [[awaitQuiescent]].
 *
 * Framing policy (authoritative, applied after route handling):
 *   - HEAD and bodyless statuses (1xx/204/304) never carry body bytes; HEAD
 *     still advertises a known `Content-Length`.
 *   - Materialized bodies go out with `Content-Length` as one `write`;
 *     unknown-length streams go out as `Transfer-Encoding: chunked`, with the
 *     chunk frames of one connection staged in [[WriteBuffer]] and flushed at a
 *     delivery boundary (see [[H1ResponseWriter]]).
 *   - Handler-set `Content-Length` / `Transfer-Encoding` / `Trailer` headers
 *     are stripped and re-derived, so the wire framing is never ambiguous.
 *   - Malformed framing fails as `400` (oversize bodies as `413`, unsupported
 *     `Expect` as `417`, unknown or CONNECT methods as `501`) with the
 *     connection closed.
 *
 * Deadlines are scheduled on one shared daemon timer (the same pattern as
 * `H2ConnectionControl` timers): `requestTimeoutMs` bounds a whole request,
 * `idleTimeout` bounds inter-request keep-alive waits. Both schedule a task on
 * a single [[java.util.concurrent.ScheduledThreadPoolExecutor]] and cancel it
 * when the turn ends, so a healthy request costs O(1) heap for its scheduled
 * task instead of a dedicated virtual thread pinned to a sleep. On expiry the
 * streams close, which unblocks the turn's read or write and ends the
 * connection; there is no concurrent error write, so a racing response can
 * never interleave with it. No monitor `synchronized` blocks and no sleep
 * polling sit on the read/write hot paths.
 *
 * Shutdown: [[drain]] sets the drain flag, closes idle keep-alive connections
 * promptly, and lets in-flight requests finish with `Connection: close` while
 * refusing new requests on draining connections; [[closeNow]] force-closes
 * every tracked connection immediately; [[awaitQuiescent]] waits on the
 * [[InFlightTracker]]. The bound listener's close remains the final teardown
 * and releases the sockets.
 *
 * Out of scope by construction: CONNECT tunnels and HTTP/1.0. TLS is terminated
 * by the listener ('connector.tlsConfig'); over TLS the negotiated ALPN must be
 * exactly `http/1.1` (wrong or absent ALPN closes before parsing). An H2
 * preface sent to this engine is a malformed request line and fails as `400` +
 * close.
 */
final class H1Transport[Ctx](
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

  private val activeConnections = new AtomicLong(0L)

  private val draining = new AtomicBoolean(false)

  private val connections = ConcurrentHashMap.newKeySet[ConnectionState]()

  /** Live connections owned by this engine (see [[awaitQuiescent]]). */
  private val inFlight = new InFlightTracker()

  private val logger =
    LoggerProvider.builder.addLogRecordProcessor(new ConsoleLogRecordProcessor).build().get("zio.http.h1.H1Transport")

  /**
   * Retention bound for the per-connection decoder. Non-prefetched bodies are
   * streamed incrementally and bounded by the read buffer; fixed-length
   * prefetched bodies are bounded by `prefetchThresholdBytes` (clamped by the
   * effective limit), and a declared over-limit head is answered `413` before
   * dispatch.
   */
  private val maxBody: Int =
    math.min(connector.maxRequestBodySize, Int.MaxValue.toLong - 65536L).toInt

  private val limits: H1Limits =
    H1Limits.Default.copy(maxUndecodedBytes = math.max(H1Limits.Default.maxUndecodedBytes, maxBody + 65536))

  /**
   * Graceful drain: idle keep-alive connections close promptly, in-flight
   * requests finish with `Connection: close`, and no new request is accepted on
   * a draining connection.
   */
  def drain(): Unit = {
    draining.set(true)
    val iterator = connections.iterator()
    while (iterator.hasNext) iterator.next().closeIfIdle()
  }

  /** Force-close every tracked connection immediately. */
  def closeNow(): Unit = {
    draining.set(true)
    val iterator = connections.iterator()
    while (iterator.hasNext) iterator.next().forceClose()
  }

  /** Block up to `timeout` for in-flight connections to settle. */
  def awaitQuiescent(timeout: Duration): Boolean = inFlight.awaitEmpty(timeout)

  def start(): BoundConnectorHandle =
    connector.bind match {
      case BindAddress.Tcp(host, port) =>
        // TLS identity comes from the connector (`Protocol.H1(tls)`); cleartext
        // `Protocol.H1C` passes None. Draining/force-close track each
        // connection in this engine; bound.close is the final listener teardown
        // and releases the socket resources.
        val listener = new TcpListener(
          host,
          port,
          connector.tlsConfig,
          conn => serveAccepted(conn),
        )
        val bound    = listener.start()
        BoundConnectorHandle(
          BoundConnector(BoundAddress.Tcp(bound.host, bound.port), connector.protocol),
          () => {
            try closeNow()
            finally bound.close()
          },
          bound.isRunning,
          bound.stopAccepting,
          () => drain(),
          timeout => awaitQuiescent(timeout),
        )
      case BindAddress.Unix(path)      =>
        throw new UnsupportedOperationException("Unix domain sockets are not implemented yet: " + path)
    }

  /**
   * Serve one accepted connection. Over TLS the negotiated ALPN must be exactly
   * `http/1.1`; a wrong or absent ALPN closes before any byte reaches the
   * parser. Cleartext (`secure = false`) is unchanged.
   */
  private[http] def serveAccepted(conn: AcceptedConnection): Unit = {
    if (conn.secure && conn.negotiatedAlpn != Some("http/1.1")) return
    activeConnections.incrementAndGet()
    try serveConnection(conn.input, conn.output, conn.peer, conn.secure)
    finally activeConnections.decrementAndGet()
  }

  private[h1] def serveConnection(input: InputStream, output: OutputStream, peer: PeerInfo): Unit =
    serveConnection(input, output, peer, secure = false)

  private def serveConnection(input: InputStream, output: OutputStream, peer: PeerInfo, secure: Boolean): Unit = {
    val state = new ConnectionState(input, output)
    connections.add(state)
    inFlight.enter()
    try {
      if (!draining.get()) {
        // Trust inputs (peer IP literal) are connection-stable: decide once per
        // connection so the per-request path never re-parses the peer IP.
        val peerTrusted = dispatch.isPeerTrusted(peer)
        connectionLoop(input, output, peer, peerTrusted, secure, state)
      }
    } catch {
      // Client disconnect and socket failure end quietly — the same severity
      // (none) H2Connection.run uses for EOF/IOException.
      case _: EOFException => ()
      case _: IOException  => ()
      case NonFatal(e)     =>
        logger.error(
          "H1 connection error",
          "protocol"      -> AttributeValue.StringValue("http/1.1"),
          "error_type"    -> AttributeValue.StringValue(e.getClass.getSimpleName),
          "error_message" -> AttributeValue.StringValue(Option(e.getMessage).getOrElse("")),
          "stacktrace"    -> AttributeValue.StringValue(stackTraceToString(e)),
        )
    } finally {
      connections.remove(state)
      inFlight.exit()
    }
  }

  private final class ConnectionState(input: InputStream, output: OutputStream) {
    private val state = new AtomicInteger(H1Transport.StateIdle)

    def enterRequest(): Boolean = {
      var current = state.get()
      var result  = false
      var done    = false
      while (!done) {
        if (current == H1Transport.StateClosing) {
          result = false
          done = true
        } else if (current == H1Transport.StateInFlight) {
          result = true
          done = true
        } else if (state.compareAndSet(H1Transport.StateIdle, H1Transport.StateInFlight)) {
          result = true
          done = true
        } else current = state.get()
      }
      result
    }

    def isInFlight: Boolean = state.get() == H1Transport.StateInFlight

    def isClosing: Boolean = state.get() == H1Transport.StateClosing

    def finishRequest(isDraining: Boolean): Unit = {
      if (isDraining) state.set(H1Transport.StateClosing)
      else state.compareAndSet(H1Transport.StateInFlight, H1Transport.StateIdle)
      ()
    }

    def closeIfIdle(): Unit =
      if (state.compareAndSet(H1Transport.StateIdle, H1Transport.StateClosing)) {
        closeQuietly(input)
        closeQuietly(output)
      }

    def forceClose(): Unit = {
      state.set(H1Transport.StateClosing)
      closeQuietly(input)
      closeQuietly(output)
    }
  }

  private def connectionLoop(
    input: InputStream,
    output: OutputStream,
    peer: PeerInfo,
    peerTrusted: Boolean,
    secure: Boolean,
    connState: ConnectionState,
  ): Unit = {
    // Head-first: the decoder emits a head as soon as the header section
    // completes, before any body byte is consumed. `onHead` routes from that
    // head, decides whether the body is buffered or discarded, and applies the
    // interim 100. Decisions are queued in head order and paired with emitted
    // requests in emission order by the same single thread, so a pipelined
    // burst keeps `Serve`/`Reject` aligned with its requests.
    val decisions          = new java.util.ArrayDeque[HeadOutcome]()
    // The framing authority for request bodies: the pure H1StreamMachine, fed
    // by the decoder's body events through the sink SPI. It is constructed with
    // the same H1Limits the decoder enforces and the connector's body cap, so
    // neither the codec caps nor `maxRequestBodySize` can drift from the wire
    // behaviour the transport promises.
    val bodySink           = new H1MachineSink(limits, connector.maxRequestBodySize)
    val decoder: H1Decoder = new H1Decoder(
      limits,
      head => onHead(head, output, decisions, bodySink, secure, connState),
    ).withBodySink(bodySink)
    // One adaptive read buffer per connection, reused across keep-alive
    // requests: small for the common case, grown while a message needs more
    // bytes, then released once the connection is caught up.
    val readBuffer         = new H1Transport.ReadBuffer()
    // One staging buffer per connection for chunked frames: reused across
    // turns, so a response costs no per-frame array.
    val writeBuffer        = new WriteBuffer()
    var alive              = true
    while (alive) {
      if (draining.get() && !connState.isInFlight) alive = false
      else {
        val cancelRequest = newRequestGuard(input, output)
        try {
          val inbound = readOneRequest(decoder, input, readBuffer, output, decisions, bodySink)
          if (connState.isClosing || (draining.get() && !connState.isInFlight)) alive = false
          else
            inbound match {
              case H1Transport.InboundClosed                       => alive = false
              case H1Transport.InboundStreamingHead                =>
                alive = handleStreamingAndRespond(
                  decoder,
                  input,
                  readBuffer,
                  decisions.poll(),
                  output,
                  writeBuffer,
                  peer,
                  peerTrusted,
                  bodySink,
                )
              case H1Transport.InboundMalformed(error)             =>
                // The machine's ordered Out is the authority for the terminal
                // response: Respond(status) then CloseConnection. A decoder-level
                // (byte-syntax) failure has no machine Out, so the same status
                // mapping is derived from the error value.
                // The machine's *current* failure is the authority for the terminal
                // response: a decoder-syntax error leaves the machine with no
                // failure, so the codec error decides. Reading the status from
                // `bodySink.out` instead would depend on the last non-abort event
                // and could leak a previous message's Respond through Abort.
                logMalformed(decoder, error)
                applyTerminalOut(bodySink.failure, error, output)
                alive = false
              // A head-time rejection that closes never waits for the body: answer
              // now (the client may not have sent it, e.g. after `Expect`).
              case H1Transport.InboundHeadRejected(status, reason) =>
                H1ResponseWriter.writeError(output, status, reason)
                alive = false
              case H1Transport.InboundRequests(requests)           =>
                var index = 0
                while (index < requests.length && alive && !cancelRequest.expired.get()) {
                  alive = handleAndRespond(requests(index), decisions.poll(), output, writeBuffer, peer, peerTrusted)
                  index += 1
                }
                if (cancelRequest.expired.get()) alive = false
            }
          if (connState.isInFlight) connState.finishRequest(draining.get())
        } finally cancelRequest.cancel()
      }
    }
  }

  /**
   * Arms the whole-request deadline for one keep-alive turn: `requestTimeoutMs`
   * from the first read until the turn ends. On expiry the streams close, which
   * unblocks the turn's read or write and ends the connection; there is no
   * concurrent error write, so a racing response can never interleave with it.
   * Non-positive disables.
   */
  private def newRequestGuard(input: InputStream, output: OutputStream): H1Transport.RequestGuard = {
    val expired    = new AtomicBoolean(false)
    val cancel     = H1Transport.armDeadline(
      connector.requestTimeoutMs,
      () => {
        expired.set(true)
        closeQuietly(input)
        closeQuietly(output)
      },
    )
    // The inter-request idle wait shares the turn: `idleTimeout` closes a
    // connection nobody speaks on anymore. Whichever guard fires first wins;
    // both are cancelled when the turn ends.
    val cancelIdle =
      H1Transport.armDeadline(connector.idleTimeout.toMillis, () => closeQuietly(input))
    new H1Transport.RequestGuard(
      expired,
      () => {
        cancel()
        cancelIdle()
      },
    )
  }

  /**
   * Reads until one request is decoded, feeding socket bytes straight into the
   * decoder slice entry point. The read array belongs to the connection: it is
   * reused across requests, doubles while a read fills it and the message is
   * still incomplete (up to [[H1Transport.ReadBuffer.MaxSize]]), and is
   * released back toward its initial size after the turn. Each read length is
   * the machine's inbound `demand` bounded by the buffer and retention room
   * (full buffer while parsing a head, where demand is `0`). After a bodyless
   * feed the in-flight head decision is drained: the interim 100 is written
   * before the next blocking read, and a close-now rejection is answered
   * immediately.
   */
  private def readOneRequest(
    decoder: H1Decoder,
    input: InputStream,
    readBuffer: H1Transport.ReadBuffer,
    output: OutputStream,
    decisions: java.util.ArrayDeque[HeadOutcome],
    bodySink: H1MachineSink,
  ): H1Transport.Inbound = {
    var outcome: H1Transport.Inbound = null
    while (outcome == null) {
      if (decoder.takeStreamingHead()) outcome = H1Transport.InboundStreamingHead
      else {
        // A streamed body can leave a pipelined request (or its head) in the
        // buffer; decode that before blocking on another socket read.
        if (decoder.bufferedBytes > 0) {
          decoder.feed(H1Transport.EmptyRead, 0, 0) match {
            case Left(error)     => outcome = H1Transport.InboundMalformed(error)
            case Right(Nil)      =>
              val pendingOutcome = handlePendingHead(decoder, decisions, output)
              if (pendingOutcome != null) outcome = pendingOutcome
            case Right(requests) => outcome = H1Transport.InboundRequests(requests)
          }
        }
        if (outcome == null) {
          val buf       = readBuffer.current
          val requested = H1Transport.readLength(decoder, bodySink, readBuffer, Long.MaxValue)
          val n         =
            try input.read(buf, 0, requested)
            catch {
              case NonFatal(_) => -2
            }
          if (n < 0) outcome = H1Transport.InboundClosed
          else if (n > 0) {
            val filled = n == buf.length
            decoder.feed(buf, 0, n) match {
              case Left(error)     => outcome = H1Transport.InboundMalformed(error)
              case Right(Nil)      =>
                if (filled) readBuffer.grow()
                val pendingOutcome = handlePendingHead(decoder, decisions, output)
                if (pendingOutcome != null) outcome = pendingOutcome
              case Right(requests) => outcome = H1Transport.InboundRequests(requests)
            }
          }
        }
      }
    }
    readBuffer.release(decoder.bufferedBytes)
    outcome
  }

  /**
   * After a feed that produced no complete request, apply the pending head's
   * interim `100 Continue` before another blocking read, answer a close-now
   * rejection immediately, or hand a streamed body's head to the dispatcher.
   */
  private def handlePendingHead(
    decoder: H1Decoder,
    decisions: java.util.ArrayDeque[HeadOutcome],
    output: OutputStream,
  ): H1Transport.Inbound = {
    if (decoder.takeStreamingHead()) return H1Transport.InboundStreamingHead
    var result: H1Transport.Inbound = null
    val pending                     = decisions.peek()
    if (pending != null) {
      sendPendingContinue(pending, output)
      pending.decision match {
        case HeadDecision.Reject(response, true) =>
          result = H1Transport.InboundHeadRejected(response.status.code, response.status.text)
        case _                                   => ()
      }
    }
    result
  }

  private def sendPendingContinue(outcome: HeadOutcome, output: OutputStream): Unit =
    if (outcome.sendContinue && !outcome.continueSent) {
      outcome.continueSent = true
      output.write(H1Transport.Continue100)
      output.flush()
    }

  /**
   * One queued head decision. `head` is the routing view built before the body;
   * `decision` is what to do with the request body and how to answer. The
   * per-connection queue preserves head order, which is emission order under
   * pipelining.
   */
  private final case class HeadOutcome(
    head: RequestHead,
    decision: HeadDecision[Ctx],
    sendContinue: Boolean,
    h1head: H1Head,
  ) {
    var continueSent: Boolean = false
  }

  /**
   * Head-first decision: build the routing view from the head alone, resolve
   * the route before any body byte is read, apply the effective body limit, and
   * choose the body delivery policy.
   *
   * Prefetch is disabled for a zero threshold; chunked, unknown-length, and
   * larger declared bodies stream. A declared body over the effective limit is
   * rejected at the head before any handler or `100 Continue` runs.
   */
  private def onHead(
    h1head: H1Head,
    output: OutputStream,
    queue: java.util.ArrayDeque[HeadOutcome],
    bodySink: H1MachineSink,
    secure: Boolean,
    connState: ConnectionState,
  ): BodyPolicy = {
    if (draining.get() || !connState.enterRequest()) return BodyPolicy.Discard
    val outcome =
      try
        if (h1head.method == "CONNECT")
          reject(Method.GET, Status.NotImplemented, close = true)
        else {
          val maybeMethod = Method.fromString(h1head.method)
          if (!maybeMethod.isPresent)
            reject(Method.GET, Status.NotImplemented, close = true)
          else {
            val method     = maybeMethod.get
            // The codec guarantees exactly one non-empty Host per accepted
            // request (see H1Decoder.validateRequestHost).
            val hostHeader = h1head.headers.firstHeaderValue("Host")
            if (hostHeader == null) reject(method, Status.BadRequest, close = true)
            else {
              val url = buildUrl(method, h1head.target, hostHeader, secure)
              if (url == null) reject(method, Status.BadRequest, close = true)
              else {
                val headers = H1Transport.buildHeaders(h1head.headers)
                // Route on the pre-proxy URL: `applyProxyUrl` only rewrites scheme
                // and authority, never the path, and proxy resolution stays at
                // emission time so a rejected head never pays for it.
                val head    = RequestHead(method, url, headers, Version.`HTTP/1.1`)
                val routed  = dispatch.decideHead(head)
                routed match {
                  case HeadDecision.Serve(route, _) =>
                    val limit = effectiveBodyLimit(route)
                    h1head.framing match {
                      case H1BodyFraming.Fixed(length) if length > limit =>
                        reject(method, Status.PayloadTooLarge, close = true)
                      case _                                             =>
                        HeadOutcome(head, routed, sendContinue(bodySink, routed), h1head)
                    }
                  case rejection                    =>
                    HeadOutcome(head, rejection, sendContinue(bodySink, rejection), h1head)
                }
              }
            }
          }
        }
      catch {
        case NonFatal(e) =>
          // Unexpected head-time failure (handler defects cannot happen yet):
          // log at the same level as a request failure and answer 500.
          logger.error(
            "H1 head error",
            "method"        -> AttributeValue.StringValue(h1head.method),
            "error_type"    -> AttributeValue.StringValue(e.getClass.getSimpleName),
            "error_message" -> AttributeValue.StringValue(Option(e.getMessage).getOrElse("")),
            "stacktrace"    -> AttributeValue.StringValue(stackTraceToString(e)),
          )
          reject(Method.GET, Status.InternalServerError, close = true)
      }
    queue.add(outcome)
    outcome.decision match {
      case HeadDecision.Serve(route, _) =>
        val limit = effectiveBodyLimit(route)
        h1head.framing match {
          case H1BodyFraming.Fixed(length) if length > 0L   =>
            val prefetch = BodyDeliveryPolicy.shouldPrefetch(
              connector = connector,
              bodyLimit = limit,
              routeMatched = true,
              hasBody = true,
              declaredLength = length,
            )
            if (prefetch) BodyPolicy.Buffer else BodyPolicy.Stream
          case H1BodyFraming.Chunked                        =>
            BodyPolicy.Stream
          case H1BodyFraming.Fixed(_) | H1BodyFraming.Empty =>
            BodyPolicy.Buffer
        }
      case HeadDecision.Reject(_, _)    =>
        BodyPolicy.Discard
    }
  }

  private def effectiveBodyLimit(route: Route[Ctx]): Long =
    BodyDeliveryPolicy.effectiveLimit(connector, route.bodyLimitBytes)

  private def reject(method: Method, status: Status, close: Boolean): HeadOutcome = {
    val head = RequestHead(method, URL.fromPath(Path.root), Headers.empty, Version.`HTTP/1.1`)
    HeadOutcome(
      head,
      HeadDecision.Reject(Response(status), close),
      sendContinue = false,
      H1Transport.EmptyH1Head,
    )
  }

  /**
   * The machine's head `Out.Continue100` is the authority for "legal Expect and
   * a pending body"; a head decision that closes the connection still
   * suppresses the interim, so the client never uploads a body nobody will
   * read.
   */
  private def sendContinue(bodySink: H1MachineSink, decision: HeadDecision[Ctx]): Boolean =
    bodySink.out.contains(Out.Continue100) && !(decision match {
      case HeadDecision.Reject(_, close) => close
      case _                             => false
    })

  /**
   * A fatal decode error poisoned the connection: the wire answer stays terse,
   * while the log carries the opt-in `fsm_trace` ring (the last request-path
   * transitions) for debugging without a stack trace. Empty when tracing is
   * off; the class separators are never produced on the hot path.
   */
  private def logMalformed(decoder: H1Decoder, error: H1Error): Unit =
    logger.error(
      "H1 malformed request",
      "protocol"      -> AttributeValue.StringValue("http/1.1"),
      "error_type"    -> AttributeValue.StringValue(error.getClass.getSimpleName),
      "error_message" -> AttributeValue.StringValue(error.message),
      "fsm_trace"     -> AttributeValue.StringValue(H1Transport.traceAttribute(decoder.trace)),
    )

  /**
   * Writes the one terminal error response for a malformed message: the
   * machine's current failure decides the status (417/413/400), else the codec
   * error's own mapping. The method always ends the turn, so `CloseConnection`
   * from the machine needs no separate wire action.
   */
  private def applyTerminalOut(
    machineFailure: Option[H1Error],
    fallback: H1Error,
    output: OutputStream,
  ): Unit = {
    val status = H1MachineSink.statusOf(machineFailure.getOrElse(fallback))
    H1ResponseWriter.writeError(output, status, H1Transport.reasonFor(status))
  }

  /**
   * Serves one emitted request using its queued head decision. `Serve` invokes
   * the pre-matched route (no second route lookup) with the body the decoder
   * retained; `Reject` writes the stored response without running a handler.
   * Returns false when the connection must close afterwards.
   */
  private def handleAndRespond(
    h1request: H1Request,
    outcome: HeadOutcome,
    output: OutputStream,
    writeBuffer: WriteBuffer,
    peer: PeerInfo,
    peerTrusted: Boolean,
  ): Boolean = {
    var responseStarted = false
    try {
      val method = outcome.head.method
      sendPendingContinue(outcome, output)
      outcome.decision match {
        case HeadDecision.Reject(response, close) =>
          if (close) {
            H1ResponseWriter.writeError(output, response.status.code, response.status.text)
            false
          } else {
            val rejectRequest =
              Request(method, outcome.head.url, outcome.head.headers, Body.empty, outcome.head.version)
            val compressed    = dispatch.applyResponseCompression(rejectRequest, response)
            responseStarted = true
            H1ResponseWriter.writeResponse(method, h1request, compressed, output, writeBuffer, draining.get())
          }
        case HeadDecision.Serve(_, _)             =>
          val body     =
            if (h1request.body.isEmpty) {
              h1request.framing match {
                case H1BodyFraming.Fixed(0L) => BodyStream.emptyDeclared(0L)
                case _                       => Body.empty
              }
            } else BodyStream.prefetched(h1request.body)
          val proxy    = dispatch.resolveProxy(outcome.head.headers, peer, peerTrusted)
          val request  =
            Request(
              method,
              dispatch.applyProxyUrl(outcome.head.url, proxy),
              proxy.headers,
              body,
              outcome.head.version,
            )
          val response =
            if (!connector.requestTelemetry) dispatch.dispatch(request, outcome.decision)
            else
              dispatch.instrumentResponse(request, "http/1.1", () => activeConnections.get())(
                dispatch.dispatch(request, outcome.decision),
              )
          responseStarted = true
          H1ResponseWriter.writeResponse(method, h1request, response, output, writeBuffer, draining.get())
      }
    } catch {
      case failure: RequestBodyException =>
        if (responseStarted) false else respondStreamFailure(outcome.head.method, failure, output)
      case NonFatal(e)                   =>
        val bodyFailure = EngineDispatch.bodyFailure(e)
        if (bodyFailure ne null) {
          if (responseStarted) false else respondStreamFailure(outcome.head.method, bodyFailure, output)
        } else {
          // Unexpected engine/conversion failure (handler defects are already
          // mapped by EngineDispatch): the same error level and fields
          // H2Transport logs per stream. The wire answer stays the detail-free
          // 500; the method is a codec-validated token, never raw attacker bytes.
          logger.error(
            "H1 request error",
            "method"        -> AttributeValue.StringValue(h1request.method),
            "error_type"    -> AttributeValue.StringValue(e.getClass.getSimpleName),
            "error_message" -> AttributeValue.StringValue(Option(e.getMessage).getOrElse("")),
            "stacktrace"    -> AttributeValue.StringValue(stackTraceToString(e)),
          )
          if (!responseStarted) H1ResponseWriter.writeError(output, 500, "Internal Server Error")
          false
        }
    }
  }

  /**
   * Serves one head-matched route whose request body is streamed. The handler
   * runs before the body is read: `Request.body` is a one-shot stream over
   * [[H1RequestBody]], and each pull parks this connection's virtual thread in
   * a socket read until the decoder has the next de-framed chunk.
   *
   * After the handler returns, an unread remainder is drained so the connection
   * stays framed for keep-alive exactly like a buffered request. A body that
   * fails while draining is answered here (413 for a limit, 400 for malformed
   * framing) because the buffered path would have answered it before dispatch;
   * a vanished peer just closes. A poisoned decoder always closes.
   */
  private def handleStreamingAndRespond(
    decoder: H1Decoder,
    input: InputStream,
    readBuffer: H1Transport.ReadBuffer,
    outcome: HeadOutcome,
    output: OutputStream,
    writeBuffer: WriteBuffer,
    peer: PeerInfo,
    peerTrusted: Boolean,
    bodySink: H1MachineSink,
  ): Boolean = {
    val method          = outcome.head.method
    // Once response bytes have started, an error must close the connection
    // rather than append a second error response to the same stream.
    var responseStarted = false
    try {
      sendPendingContinue(outcome, output)
      outcome.decision match {
        case HeadDecision.Serve(route, _)         =>
          val limit        = effectiveBodyLimit(route)
          val cursor       = new H1RequestBody(
            decoder,
            budget => readMoreBody(decoder, input, readBuffer, bodySink, budget),
            limit,
          )
          val declared     = outcome.h1head.framing match {
            case H1BodyFraming.Fixed(length) => Some(length)
            case _                           => None
          }
          val body         = BodyStream.streamed(() => cursor.next(), declared)
          val proxy        = dispatch.resolveProxy(outcome.head.headers, peer, peerTrusted)
          val request      =
            Request(
              method,
              dispatch.applyProxyUrl(outcome.head.url, proxy),
              proxy.headers,
              body,
              outcome.head.version,
            )
          val response     =
            if (!connector.requestTelemetry) dispatch.dispatch(request, outcome.decision)
            else
              dispatch.instrumentResponse(request, "http/1.1", () => activeConnections.get())(
                dispatch.dispatch(request, outcome.decision),
              )
          val forwardsBody = BodyForwarding.rootOf(response.body) eq body
          // A caught cursor failure is still terminal: never skip it just
          // because the handler returned the claimed request body.
          val drainFailure = if (forwardsBody) cursor.terminalFailure else cursor.drain()
          if (drainFailure != null) respondStreamFailure(method, drainFailure, output)
          else {
            val requestForWriter =
              H1Request(
                outcome.h1head.method,
                outcome.h1head.target,
                outcome.h1head.headers,
                H1Transport.EmptyBody,
                outcome.h1head.framing,
                H1Headers.Empty,
              )
            responseStarted = true
            val keepAlive        =
              H1ResponseWriter.writeResponse(method, requestForWriter, response, output, writeBuffer, draining.get()) &&
                !decoder.poisoned && !draining.get()
            if (forwardsBody && keepAlive && !cursor.isEnded) {
              // Response bytes are already on the wire; a drain failure can
              // only close the connection, never emit a trailing error response.
              if (cursor.drain() != null) false else keepAlive
            } else keepAlive
          }
        case HeadDecision.Reject(response, close) =>
          // Unreachable: a reject head never selects BodyPolicy.Stream. Kept
          // total and conservative (answer, then close).
          if (close) {
            H1ResponseWriter.writeError(output, response.status.code, response.status.text)
            false
          } else {
            val rejectRequest =
              Request(method, outcome.head.url, outcome.head.headers, Body.empty, outcome.head.version)
            val compressed    = dispatch.applyResponseCompression(rejectRequest, response)
            responseStarted = true
            H1ResponseWriter.writeResponse(
              method,
              H1Transport.emptyRequest(method),
              compressed,
              output,
              writeBuffer,
              draining.get(),
            )
          }
      }
    } catch {
      case failure: RequestBodyException =>
        if (responseStarted) false else respondStreamFailure(method, failure, output)
      case NonFatal(e)                   =>
        val bodyFailure = EngineDispatch.bodyFailure(e)
        if (bodyFailure ne null) {
          if (responseStarted) false else respondStreamFailure(method, bodyFailure, output)
        } else {
          logger.error(
            "H1 request error",
            "method"        -> AttributeValue.StringValue(outcome.h1head.method),
            "error_type"    -> AttributeValue.StringValue(e.getClass.getSimpleName),
            "error_message" -> AttributeValue.StringValue(Option(e.getMessage).getOrElse("")),
            "stacktrace"    -> AttributeValue.StringValue(stackTraceToString(e)),
          )
          if (!responseStarted) H1ResponseWriter.writeError(output, 500, "Internal Server Error")
          false
        }
    } finally readBuffer.release(decoder.bufferedBytes)
  }

  /**
   * How a streamed body's terminal failure reaches the wire. A limit failure is
   * `413` and an invalid framing is `400`, the same statuses the buffered path
   * uses; a vanished peer has nobody to answer and just closes.
   */
  private def respondStreamFailure(method: Method, failure: Throwable, output: OutputStream): Boolean =
    failure match {
      case _: RequestBodyException.TooLarge  => H1ResponseWriter.writeError(output, 413, "Payload Too Large"); false
      case _: RequestBodyException.Malformed => H1ResponseWriter.writeError(output, 400, "Bad Request"); false
      case _: RequestBodyException.Aborted   => false
      case other                             =>
        logger.error(
          "H1 streamed body error",
          "method"        -> AttributeValue.StringValue(method.toString),
          "error_type"    -> AttributeValue.StringValue(other.getClass.getSimpleName),
          "error_message" -> AttributeValue.StringValue(Option(other.getMessage).getOrElse("")),
        )
        H1ResponseWriter.writeError(output, 500, "Internal Server Error")
        false
    }

  /**
   * Reads more socket bytes into the streamed body's decoder buffer, bounded by
   * the machine's demand, the read buffer, the retention room and the route's
   * remaining body allowance. Returns false on EOF or a closed socket; the
   * cursor then reports an aborted body.
   */
  private def readMoreBody(
    decoder: H1Decoder,
    input: InputStream,
    readBuffer: H1Transport.ReadBuffer,
    bodySink: H1MachineSink,
    bodyBudget: Long,
  ): Boolean = {
    val buf       = readBuffer.current
    val requested = H1Transport.readLength(decoder, bodySink, readBuffer, bodyBudget)
    val n         =
      try input.read(buf, 0, requested)
      catch {
        case NonFatal(_) => -1
      }
    if (n <= 0) false
    else {
      if (n == buf.length) readBuffer.grow()
      // A retention overflow sets the decoder's terminal failure and poisons
      // it; returning true lets the next pullBody() replay that failure
      // (TooLarge) instead of being mistaken for a closed peer (Aborted).
      decoder.feedStreamingBody(buf, 0, n) match {
        case Left(_)  => ()
        case Right(_) => ()
      }
      true
    }
  }

  /**
   * URL parity with H2 (`H2Transport.parseUrl`): every accepted request's URL
   * carries a scheme and an authority. Origin-form and `*` targets resolve the
   * validated `Host` header over the connection's scheme (`https` for TLS,
   * `http` for cleartext); an absolute-form target keeps its own scheme and
   * authority (the codec already proved it agrees with `Host`). A trusted
   * `X-Forwarded-Proto`/`-Host` still overrides downstream via
   * `dispatch.applyProxyUrl`, exactly like H2.
   */
  private def buildUrl(method: Method, target: String, hostHeader: String, secure: Boolean): URL | Null =
    if (target == "*") {
      if (method == Method.OPTIONS) applyHostAuthority(URL.fromPath(Path.root), hostHeader, secure)
      else null
    } else {
      URL.parse(target) match {
        case Right(url) =>
          if (isAbsoluteForm(target)) url
          else applyHostAuthority(url, hostHeader, secure)
        case Left(_)    => null
      }
    }

  /**
   * The codec's absolute-form discriminator: an `http://` / `https://` prefix.
   */
  private def isAbsoluteForm(target: String): Boolean =
    target.regionMatches(true, 0, "https://", 0, 8) || target.regionMatches(true, 0, "http://", 0, 7)

  /**
   * Applies the validated `Host` header authority (host and optional port,
   * `[IPv6]` bracketed forms included) plus the connection scheme (`https` over
   * TLS, `http` cleartext), mirroring `H2Transport.parseUrl`'s `:authority`
   * handling exactly — including the raw-value fallback when
   * `Header.Host.parse` rejects.
   */
  private def applyHostAuthority(url: URL, hostHeader: String, secure: Boolean): URL = {
    val withScheme = url.scheme(if (secure) Scheme.HTTPS else Scheme.HTTP)
    Header.Host.parse(hostHeader) match {
      case host: Header.Host =>
        val withHost = withScheme.host(host.host)
        val port     = host.port
        if (port.isPresent) withHost.port(port.get) else withHost
      case _                 => withScheme.host(hostHeader)
    }
  }

  private def closeQuietly(resource: AutoCloseable): Unit =
    if (resource != null) {
      try resource.close()
      catch {
        case NonFatal(_) => ()
      }
    }

  private def stackTraceToString(e: Throwable): String = {
    val sw = new java.io.StringWriter()
    e.printStackTrace(new java.io.PrintWriter(sw))
    sw.toString
  }
}

object H1Transport {

  private val StateIdle: Int     = 0
  private val StateInFlight: Int = 1
  private val StateClosing: Int  = 2

  private val Continue100: Array[Byte] = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)

  /** Empty feed for draining bytes already buffered by the decoder. */
  private val EmptyRead: Array[Byte] = new Array[Byte](0)

  /**
   * Sizes the next socket read from the machine's body demand: min(read buffer
   * capacity, retention room, demand, remaining route body allowance), never
   * zero so framing/header progress can still be made. When demand is `0`
   * (head, trailers, next pipelined request) the buffer and retention bounds
   * alone apply; headers stay readable at full buffer size.
   */
  private[h1] def readLength(
    decoder: H1Decoder,
    bodySink: H1MachineSink,
    readBuffer: ReadBuffer,
    bodyBudget: Long,
  ): Int = {
    val capacity      = readBuffer.current.length
    val retentionRoom = decoder.limits.maxUndecodedBytes.toLong - decoder.bufferedBytes.toLong
    val retentionCap  = if (retentionRoom > 0L) math.min(retentionRoom, Int.MaxValue.toLong).toInt else 1
    val cap           = math.min(capacity, retentionCap)
    val demand        = bodySink.demand
    if (demand <= 0) math.max(1, cap)
    else {
      val demandCap = math.min(cap, demand)
      if (bodyBudget < demandCap.toLong)
        math.max(1, math.min(bodyBudget, Int.MaxValue.toLong).toInt)
      else math.max(1, demandCap)
    }
  }

  /** Empty body chunk for the response writer's request view. */
  private[h1] val EmptyBody: Chunk[Byte] = Chunk.fromArray(new Array[Byte](0))

  /** Synthetic head for reject shapes that never carry a body. */
  private[h1] val EmptyH1Head: H1Head =
    H1Head("GET", "/", H1Headers.Empty, H1BodyFraming.Empty, expectContinue = false)

  /** Minimal request view for a writer call with no decoded body. */
  private[h1] def emptyRequest(method: Method): H1Request =
    H1Request(method.toString, "/", H1Headers.Empty, EmptyBody, H1BodyFraming.Empty, H1Headers.Empty)

  private[h1] sealed trait Inbound

  private[h1] case object InboundClosed extends Inbound

  /** A `Stream` route's head completed; its body is pulled by the handler. */
  private[h1] case object InboundStreamingHead extends Inbound

  private[h1] final case class InboundMalformed(error: H1Error) extends Inbound

  private[h1] final case class InboundRequests(requests: List[H1Request]) extends Inbound

  private[h1] final case class InboundHeadRejected(status: Int, reason: String) extends Inbound

  /**
   * Per-connection socket read buffer. Starts small, doubles while a partial
   * message keeps filling it, and is capped at [[ReadBuffer.MaxSize]].
   *
   * After a turn a grown array is released back toward `InitialSize`, but never
   * below the bytes the decoder still holds for the next message: a pipelined
   * partial request keeps the room it already needs instead of forcing the next
   * turn to grow again immediately. `current` is the array to pass to
   * `InputStream.read` and to [[H1Decoder.feed]]'s slice overload.
   */
  private[h1] final class ReadBuffer(
    val initialSize: Int = ReadBuffer.InitialSize,
    val maxSize: Int = ReadBuffer.MaxSize,
  ) {
    require(initialSize > 0 && initialSize <= maxSize, s"invalid read buffer sizes: $initialSize..$maxSize")

    private var bytes: Array[Byte] = new Array[Byte](initialSize)

    def current: Array[Byte] = bytes

    def length: Int = bytes.length

    /**
     * Doubles the buffer after a read filled it while the message is
     * incomplete.
     */
    def grow(): Unit =
      if (bytes.length < maxSize) bytes = new Array[Byte](math.min(bytes.length * 2, maxSize))

    /**
     * Releases a grown buffer after a request, keeping at least `pendingBytes`
     * of room.
     */
    def release(pendingBytes: Int): Unit =
      if (bytes.length > initialSize) {
        val floor = math.max(initialSize, math.min(bytes.length, pendingBytes))
        if (floor < bytes.length) bytes = new Array[Byte](floor)
      }
  }

  private[h1] object ReadBuffer {
    val InitialSize: Int = 1024
    val MaxSize: Int     = 65536
  }

  /**
   * Per-turn deadline state: `expired` trips when the guard fires, `cancel`
   * disarms both the request and idle guards.
   */
  private[h1] final class RequestGuard(val expired: AtomicBoolean, val cancel: () => Unit)

  /** Hard character cap for the `fsm_trace` log attribute. */
  private val MaxTraceChars: Int = 4096

  /**
   * Bounded `fsm_trace` attribute: the newest [[H1Trace.DefaultDumpLimit]]
   * transitions, hard-capped in characters so a log record stays small even if
   * a caller raises the entry limit.
   */
  private[h1] def traceAttribute(trace: H1Trace): String =
    truncateTrace(trace.dump(H1Trace.DefaultDumpLimit))

  private[h1] def truncateTrace(dump: String): String =
    if (dump.length <= MaxTraceChars) dump
    else dump.substring(0, MaxTraceChars) + "\n...(truncated)"

  private[h1] def reasonFor(status: Int): String =
    status match {
      case 417 => "Expectation Failed"
      case 413 => "Payload Too Large"
      case _   => "Bad Request"
    }

  /**
   * One-shot deadline on the shared timer. The task fires once at `timeoutMs`;
   * cancelling it removes the task from the delay queue
   * (`removeOnCancelPolicy`), so a completed turn leaves nothing behind.
   * Non-positive disables.
   */
  private[h1] def armDeadline(timeoutMs: Long, onExpire: () => Unit): () => Unit =
    if (timeoutMs <= 0L) () => ()
    else {
      val future = scheduler.schedule(
        new Runnable {
          def run(): Unit = onExpire()
        },
        timeoutMs,
        TimeUnit.MILLISECONDS,
      )
      () => {
        future.cancel(false)
        ()
      }
    }

  /**
   * Shared deadline timer: one daemon platform thread services every request
   * and idle deadline, so arming costs a queued task instead of a virtual
   * thread parked in `Thread.sleep` until the turn ends. Cancelled tasks are
   * removed from the delay queue immediately.
   */
  private val scheduler: ScheduledThreadPoolExecutor = {
    val factory: ThreadFactory = new ThreadFactory {
      private val counter                = new AtomicInteger(0)
      def newThread(r: Runnable): Thread = {
        val thread = new Thread(r, "zio-http-h1-timer-" + counter.incrementAndGet())
        thread.setDaemon(true)
        thread
      }
    }
    val executor               = new ScheduledThreadPoolExecutor(1, factory)
    executor.setRemoveOnCancelPolicy(true)
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    executor
  }

  /**
   * Strips engine-owned framing headers so the wire framing is derived exactly
   * once, downstream. `Trailer` goes too: request trailers are never forwarded
   * and responses never emit them.
   */
  /**
   * Materialises a decoded header section for the http model. The request
   * decoder retains the section as a byte block, so the hot path wraps those
   * arrays with `Headers.fromSlices` instead of building two `String`s per
   * field. The codec rejects header-value bytes >= 0x80, so the section is
   * ASCII (a strict subset of the UTF-8 `fromSlices` decodes) - the eager
   * builder is kept as the fallback for constructed headers and as an oracle.
   */
  private[h1] def buildHeaders(headers: H1Headers): Headers =
    if (headers.isSliceBacked) {
      val block = headers.headerBlock
      Headers.fromSlices(
        IArray.unsafeFromArray(block.bytes),
        IArray.unsafeFromArray(block.nameOffsets),
        IArray.unsafeFromArray(block.nameLengths),
        IArray.unsafeFromArray(block.valueOffsets),
        IArray.unsafeFromArray(block.valueLengths),
      ) match {
        case Right(built) => built
        case Left(_)      => buildHeadersEager(headers)
      }
    } else buildHeadersEager(headers)

  private def buildHeadersEager(headers: H1Headers): Headers = {
    val pairs   = H1ModelConversion.toFieldPairs(headers)
    val builder = HeadersBuilder.make(pairs.length)
    var index   = 0
    while (index < pairs.length) {
      builder.add(pairs(index)._1, pairs(index)._2)
      index += 1
    }
    builder.build()
  }

}
