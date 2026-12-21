# Streaming request bodies (design)

Status: implemented across the `stream-body-*` stack. Parent:
`docs/plans/stream-machine-design.md`.

## Objective

Hand a request body to a handler while the peer is still uploading it, with
bounded receive memory and no change to the synchronous `Handler` contract.
Streaming is the default engine behaviour on both HTTP/1.1 and HTTP/2. There is
no route-level body mode; a small declared body is prefetched invisibly by a
header-based heuristic, and everything else streams.

## Hard constraint

No existing public method or call shape breaks. The stack adds only these
additive public pieces:

- `Handler.handle(request, context, vars, scope)` is untouched, and
  `Handler.extracted` is now public so external middleware authors can wrap a
  route handler (together with [[Routes#mapHandlers]] or [[Route#withHandler]])
  without losing route metadata.
- A streamed body is still `Request.body: Body`; `Request` and `Response` gain
  no field.
- `Routes` gains `mapHandlers`, and `Route` gains `bodyLimit(maxBytes)` and
  `withHandler`; `Route(pattern, handler)` keeps its exact call shape.
- `Connector` gains `prefetchThresholdBytes` (default 64 KiB; `0` disables
  prefetch for non-empty bodies).
- `RequestBodyException` is a new public sealed abstract `RuntimeException`
  (not an `IOException`) with `TooLarge`, `Malformed`, and `Aborted` cases.

Source-compatibility note: existing calls compile unchanged, but this stack is
not binary-compatible with older v4 snapshots for `Connector` (case-class
arity/copy/unapply changes from the added field), `H2ConnectionControl` (an
auxiliary old-arity constructor is kept), removal of the legacy
`H2Transport.RequestBodyTooLarge`/`RequestBodyLengthMismatch`/`StreamTimeout`
companions in favour of `RequestBodyException`, and widening
`Handler.extracted` to public. A typed live-body API is deferred as a separate
additive surface rather than a signature change to the core types.

## No route-level body mode

Every route streams by default. `Route.BodyMode`, `Route#streamBody` and
`Route#bodyMode` do not exist. The engine decides prefetch vs live stream from
the request head plus matched route metadata (the route body limit):

```
effectiveLimit = min(connector.maxRequestBodySize, route.bodyLimitBytes.getOrElse(Long.MaxValue))
prefetchLimit  = min(connector.prefetchThresholdBytes, effectiveLimit)

declared Content-Length > 0 and <= prefetchLimit  -> prefetch before dispatch
declared Content-Length > effectiveLimit           -> reject at head before handler
malformed declared length                          -> reject at head before handler
declared Content-Length == 0                       -> empty body with length Maybe.present(0)
chunked / unknown / larger declared body           -> live stream
```

- `Connector.prefetchThresholdBytes` defaults to 64 KiB; `0` disables prefetch
  for all non-empty bodies (a declared `Content-Length: 0` is still an empty
  body reporting length 0). Both transports use the single shared
  `BodyDeliveryPolicy` for the effective limit and prefetch decision.
- Prefetch is invisible to handlers: both paths build the same `Body` contract.
- Prefetched small requests keep the cheap materialised path and short-circuit
  declared framing/length/cap errors before dispatch.

Options evaluated for the prefetch heuristic: removing prefetch entirely (most
uniform, but gives up the bounded fast path for ordinary small declared bodies
and the already-approved connector knob), keeping per-transport threshold logic
(two copies drift), or sharing one policy with explicit semantics. The shared
`BodyDeliveryPolicy` option was chosen: declared over-limit/malformed heads are
always rejected before dispatch, `0` truly disables prefetch for non-empty
bodies, the body timeout stops at peer `END_STREAM` rather than penalising a
running handler on the streamed path, body errors are the same public
`RequestBodyException` on both paths, and forwarding `request.body` works
identically whether the body was prefetched or streamed.
- Streamed chunked/unknown bodies and larger declared bodies dispatch at the
  head; their framing/cap errors surface while the handler reads (or during the
  HTTP/1.1 drain before the response is written), still producing the
  protocol's `413`/`400` or reset and closing without serving a poisoned
  follow-up request.

## Handler-visible body

One contract, `Request.body: Body`, one-shot:

- `length` is `Maybe[Long]`: present with the declared/expected length when the
  head declares one, for both prefetched and streamed bodies (including a
  declared `Content-Length: 0`); absent for chunked/unknown bodies in both
  paths.
- Eager aggregation (`toChunk`, `toArray`, `text`) collects chunks in bulk
  directly into one `Chunk` (zero-copy when there is a single chunk), capped
  by the transport cursor, instead of boxing byte by byte.
- Streaming reads use the unboxed `Byte` lane (`readByte`/`readBytes`) with no
  per-byte boxing.
- The first consumer claims the body; later reads see end-of-stream. Constructed
  `Body` values such as `Body.fromChunk` remain reusable.
- Blocking terminal reads park the handler's virtual thread (HTTP/1.1 socket
  read; HTTP/2 mux queue poll in `awaitFrame`).
- Body-read failures surface as the public transport-neutral
  `RequestBodyException` (`TooLarge(limit)`, `Malformed(detail)`,
  `Aborted(detail)`). The engine has already applied the protocol consequence
  and rethrows it past the defect handler; handlers can match on one type on
  both HTTP/1.1 and HTTP/2.
- Returning `request.body` directly as the response body is supported on both
  protocols: the response writer consumes the live request body and forwards
  the bytes (simple proxy/echo workflow). HTTP/1.1 skips the pre-response drain
  for that identity case; HTTP/2 skips response-first cancellation while the
  response streams the body.

Implementation: `RequestBodyChunkStream` in `zio.blocks.streams` (one-shot
stream with bulk `Chunk` collection and unboxed byte reader) is exposed through
`zio.http.BodyStream.fromChunks`, `prefetched`, and `streamed`.

## Pull/demand contract (HTTP/2)

One pull = one DATA frame payload:

```
handler read -> cursor.next()
  streaming body: dequeue the next frame from the mux queue (blocking receive;
    each batch emits at most one stream/connection WINDOW_UPDATE)
  prefetched body: BodyStream.prefetched serves its one materialized chunk once
  DATA: cap check, length check, deliver Chunk; on END_STREAM -> End
  HEADERS (trailers): must be END_STREAM -> End; names dropped
  WINDOW_UPDATE: ignored (send-window traffic is not body data)
  mux error (peer RST/close): terminal read failure (RequestBodyException)
```

There is no look-ahead thread, queue or per-chunk fiber; the handler's own
virtual thread is the only consumer. The receive window, not the handler, is
what tells the peer to stop.

Failures are public [[zio.http.RequestBodyException]] values;
`EngineDispatch.invokeHandler` rethrows them so the transport maps them to their
protocol outcome (413/400/reset/close) rather than a defect-handler 500.

## Backpressure and credit (HTTP/2)

`FlowController` owns both receive windows. For a streaming body:

- Per-stream receive credit is emitted when the handler pulls a frame
  (`onStreamingDataPulled`), so a slow consumer stops the peer at the stream's
  advertised 64 KiB window instead of growing the mux queue; no RST is needed.
- Connection receive credit is emitted when DATA is queued for a stream already
  marked streaming or buffered (`onStreamingDelivery`), so one slow stream never
  stalls siblings.
- Prefetch streams call `markBuffered` before reading; that settles queued
  frames and makes later delivery credit immediately, and `onDataDequeued` then
  credits only the per-stream window (no double connection credit).
- Frames queued before the delivery mode is decided are recorded as
  `uncredited` and claimed into the connection pool on streaming claim,
  buffered mark, cursor pull, or at stream teardown unconditionally. Thus a
  non-streaming/prefetch stream torn down with queued DATA cannot leak the
  connection receive window.

All `streamStates` accesses (`H2IntTable`, non-thread-safe) are serialized by
the controller lock, including streaming marks, pulls, credit claims, release,
and test accessors. `onStreamingDelivery` classifies one frame atomically and,
if the stream was already removed, credits the connection pool directly so a
publication/teardown race cannot leak connection credit.

## 413 / Expect / trailers / reset codes

| case | HTTP/1.1 | HTTP/2 |
|---|---|---|
| declared `content-length` over effective limit | `413` at the head, before `100 Continue`, connection closes | `RST_STREAM(FLOW_CONTROL_ERROR)` at the head, before the handler, without draining |
| malformed/negative declared length | `400`/head error | `RST_STREAM(PROTOCOL_ERROR)` at the head |
| chunked/unknown body crosses the effective limit | `413` at the crossing chunk, connection closes | `RST_STREAM(FLOW_CONTROL_ERROR)` at the crossing frame |
| declared vs received length mismatch / truncation | `400` for malformed chunked framing; a truncated fixed body at peer EOF is a quiet close | `RST_STREAM(PROTOCOL_ERROR)` |
| trailing request trailers | validated/dropped | must carry `END_STREAM`, size/forbidden-field validated, names dropped, otherwise reset |
| `Expect: 100-continue` | interim written before body pull, suppressed on close rejections (413/400/417); non-closing rejections still interim then discard | not an H2 concept |

The handler never receives an over-limit byte: HTTP/1.1 enforces the effective
limit at the head for declared lengths and passes the remaining budget into
streaming pulls (`H1Decoder`/`H1RequestBody`) so a crossing chunk fails before
it is copied or returned, mapping `RetentionOverflow`/`BodyTooLarge` to `413`;
HTTP/2 uses the shared `H2RequestBody` cap/length check before retaining each
DATA payload and before emitting its credit, in both the prefetch and cursor
paths.

## Response-first and teardown

- HTTP/2 response-first (RFC 9113 section 8.1): when the handler returns before
  the peer's `END_STREAM` without forwarding the request body, the complete
  response is written first and the remaining upload is cancelled with
  `RST_STREAM(NO_ERROR)` instead of being drained. The body timer is cancelled
  before response frames so its `CANCEL` cannot race them. If the response body
  is the live `request.body` (forwarding/proxy), the response writer consumes
  it instead and no cancel reset is sent. `bodyTimeoutMs` stops once the peer's
  `END_STREAM` is observed (`peerEnded`), even if the handler is still running.
- HTTP/1.1 has no per-message reset, so an unread remainder is drained after
  the handler returns (retaining nothing) to keep the connection framed; a
  drain failure (limit/malformed) yields the same `413`/`400` the buffered path
  would have produced, and pipelined heads already in the decoder buffer are
  handled in order (`100 Continue` or close-now rejection). When the response
  body is the live `request.body`, the pre-response drain is skipped and the
  response writer pulls the cursor through the connection; a stored cursor
  failure still takes precedence (413/400/close) even if the handler catches it
  and returns the same body. If a mid-stream forwarded write fails after
  response bytes started, the connection closes without a second error
  response.
- HTTP/2 local resets from the transport go through `H2Connection.sendReset`,
  which publishes the locally-reset marker before writing the RST and removes
  `activeStreams`, `streamLifecycles`, and `decodedRequestHeaders`; no map
  entry leaks on cap, length, timeout, or response-first resets. Timer resets
  (`H2ConnectionControl`) invoke the same `sendReset` via a callback, so timeout
  resets get identical cleanup. Peer `RST_STREAM` ids are also marked so
  trailing DATA is drained without echoing a reset.
- A closed stream's trailing `HEADERS` racing a reset is dropped after HPACK
  decode (to keep the shared dynamic table in sync) rather than treated as a
  new stream. Only stream ids marked reset (local resets and peer resets, in a
  pruned bounded set) are tolerated; reusing a normally-completed id stays a
  protocol error. Closed-stream `DATA` is dropped silently and credited on the
  connection window; the stream machine still emits `STREAM_CLOSED` for
  in-flight DATA that arrives while a stream is half-closed(remote).
- A frame whose stream disappears between the closed-stream pre-check and
  delivery (concurrent reset/cancel) is handled without throwing: DATA is
  credited and dropped; HEADERS is dropped if reset-marked and remains a
  protocol error otherwise.
- Response HEADERS writes check `stream.isClosed` inside the connection write
  lock and abort with the response-aborted path, so a timer/reset RST can never
  be followed by HEADERS on the wire.
- `isNewClientStream` is `mux.get(id).isEmpty && id > highestStreamId`, so
  frame handling cannot re-open an already-closed id.

## Per-route limits

`Route#bodyLimit(maxBytes)` (positive) is independent route metadata stored as
`bodyLimitBytes: Option[Long]`; a repeated call replaces the previous limit.
Middleware wrapping rebinds the handler with `route.withHandler(...)` or
`Routes#mapHandlers(...)` (both public), preserving the limit. The effective
limit is always `min(connector.maxRequestBodySize,
route.bodyLimitBytes.getOrElse(MaxValue))`, computed once by
`BodyDeliveryPolicy` together with the shared prefetch decision.

- HTTP/1.1: `H1Transport.onHead` applies the effective limit before queueing
  `100 Continue`; a declared over-limit body answers `413` and closes. For
  streaming bodies `H1RequestBody` enforces the route limit on each pulled
  chunk (`RequestBodyException.TooLarge` -> `413`) before it is returned to
  the handler.
- HTTP/2: `H2Transport` applies the effective limit at the head for declared
  lengths (immediate reset, no drain) and passes it to the cursor/prefetch read
  for mid-stream crossing resets.

## H1 streaming specifics

`H1Decoder` keeps one request state machine for head and body scanning; the
same fixed/chunk-size/chunk-data/trailer steps serve buffered and streamed
bodies, branching only on retention mode (the `Stream` policy leaves the
request un-emitted and exposes `pullBody(): BodyPull` /
`feedStreamingBody(bytes)` to the driver's cursor). The effective route limit
is not carried in decoder state: `H1Transport.onHead` rejects declared
over-limit heads and `H1RequestBody` enforces the limit per pulled chunk.
`H1RequestBody` is the cursor: it reads the socket on `NeedMore` and maps
failures onto `RequestBodyException`. Chunked streaming is incremental:
payload slices are handed out as bytes arrive (no whole-chunk buffering even
for a chunk near the cap), `H1StreamMachine` accepts partial `Data` slices,
and the CRLF terminator is verified after the last payload byte. `Expect:
100-continue` is delayed until dispatch unless the head is rejected; leftover
pipelined bytes are processed before another socket read; the adaptive
`ReadBuffer` is released after each turn (including streaming turns).

## Tests and evidence

- `H1StreamingRequestBodySpec`: live streaming latch, incremental large-chunk
  streaming, chunked body, body forwarding (`request.body` as response) and
  partial-read forwarding drain, caught-limit forwarding rejection, decoder
  buffer-boundary keep-alive, split CRLF, ignore/drain keep-alive, early stop,
  pipelined requests, `Expect: 100-continue`, connector and route-level limits
  (declared head 413 before 100 Continue, chunked crossing 413 + close),
  middleware metadata preservation through `Routes#mapHandlers`,
  `requestDump`/`responseDump` one-shot rebuilds, public
  `RequestBodyException`, declared vs unknown lengths, prefetch threshold
  buffering vs live streaming.
- `H2StreamingRequestBodySpec`: chunk boundaries with byte digest, first-frame
  latch, slow consumer window/credit behavior (latch-driven), mid-stream cap
  reset with surviving sibling, peer abort/EOF with no RST echo, trailers
  (END_STREAM, size limit, forbidden/pseudo fields), body forwarding and
  partial-read tail cancellation, prefetch/streaming parity, `readAll` batch
  credit and cap-before-retain, declared vs unknown lengths, prefetch threshold
  buffering vs live streaming, head-time route-limit reset without drain, and
  response-first `NO_ERROR` cancel.
- `H2ConnectionSpec`: unknown, wrong-parity and skipped stream ids close the
  connection explicitly (EOF, not timeout false-positive); peer RST/HEADERS
  cleanup pinned in `H2RstMidUploadSpec`.
- `H2ReceiveWindowAccountingSpec`: PADDED DATA wire-size charge includes the
  mandatory zero pad-length byte.
- `CoreMiddlewareSpec`: `serveDirectory`/`serveResources` narrowing, timeout
  propagation of `RequestBodyException`; external-package
  `ExternalMiddlewareSpec` pins public middleware wrapping and route metadata.
- `FlowControllerStreamingCreditSpec`: streaming/buffered delivery
  classification, deferred pre-decision claim, teardown credit for undecided
  and removed streams, no double connection credit on buffered dequeue.
- `H2SlowStreamSpec`: body timeout stops at peer `END_STREAM` so a handler may
  outlive the body timeout, and timer resets clean stream bookkeeping
  (trailing HEADERS and siblings survive).
- Mixed live/updated suites (`H2ConnectionSpec`, `H2RstMidUploadSpec`,
  `H2ContinuationFloodSpec`, `H2SlowStreamSpec`, `H2FlowControlConformanceSpec`,
  `StreamingEdgeSpec`, `StreamingBodySpec`, `SseDelayIntegrationSpec`,
  `H1MachineLifecycleSpec`, `H1RequestSmugglingSpec`, `H1MachineSinkAdapterSpec`,
  `H1SmokeSpec`) are updated alongside the stack and re-run green together with
  the remaining `H1TransportLimitsSpec`, `H2BodyBoundSpec`, `H2HardeningMatrixSpec`,
  `H2TransportCoverageSpec`, `FlowControllerSpec`, and `H2FlowControl*` suites.
- Allocation/heap evidence harness: `H2StreamingBodyHarness` (see
  `docs/plans/h2-streaming-body-evidence.md`); it compares eager `toChunk`
  aggregation against incremental streaming on the same default streaming
  transport.

## Follow-ups (not this stack)

- Request trailers surfaced to the handler: validated and dropped, not surfaced
  to handlers (decision A, `docs/plans/issues/request-trailers.md`).
- A typed live-body API, if ever needed, as a separate additive surface.
