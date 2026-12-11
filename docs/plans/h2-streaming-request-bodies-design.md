# H2 streaming request bodies (design, increment 1)

Status: design + first production slice. Base `v4.x` `6dbeda78`. Worktree
`zio-http-streaming-v4` (jj `streaming-v4`).
Issue: `docs/plans/issues/h2-streaming-request-bodies.md`.
Parent: `docs/plans/stream-machine-design.md`.

## Objective

Hand an H2 request body to a handler while the peer is still sending it, with
bounded receive memory and no change to the synchronous `Handler` contract.
`Buffer` and `Discard` stay the default and keep their current
materialize-before-dispatch semantics.

## Hard constraint (STOP condition)

The slice must not change `Handler`, `Request`, `Response` or `Routes` public
signatures. It does not:

- `Handler.handle(request, context, vars, scope)` is untouched. A streamed body
  is still `Request.body: Body`; it is a lazily pulled `Body` instead of a
  chunk-backed one.
- `Request`/`Response` gain no field.
- `Routes` gains no member.
- `Route` gains one additive, defaulted body-mode field plus one opt-in method
  (`Route(...)` keeps its exact call shape). That is the route-level switch; see
  below.

If a future step needs a *typed* live-body API (`TypedRequest[HasBody]`,
`BodyCursor`), it is a new API surface, not a signature change to the existing
four types. It is not part of this slice; the prototype in
`zio-http-bodyapi-058` remains the reviewed shape for that follow-up.

## Route-level body mode

```scala
// zio-http-core
final class Route[-Ctx] private (
  val pattern: RoutePattern[Any],
  val handler: Handler[Ctx, Any],
  private[http] val bodyMode: Route.BodyMode,
) {
  /** Opt this route into a live, incrementally pulled request body. */
  def streamBody: Route[Ctx]
}

object Route {
  sealed trait BodyMode
  object BodyMode {
    case object Buffer extends BodyMode // default: read before dispatch
    case object Stream extends BodyMode // do not read before dispatch
  }
}
```

- `Route(pattern, handler)` is unchanged and yields `Buffer`.
- `Route(pattern, handler).streamBody` opts in. One extra word on the route
  line; no adapter name, no handler wrapper.
- `EngineDispatch.decideHead` maps `Buffer -> BodyPolicy.Buffer`,
  `Stream -> BodyPolicy.Stream`. The existing `HeadDecision.Serve` already
  carries a `BodyPolicy`, so no dispatch type changes.
- `Discard` is not a route mode: it is the engine's choice for rejects.
- H1 keeps treating `BodyPolicy.Stream` as `Buffer` (documented in
  `H1Model.BodyPolicy`): H1 streaming is a separate increment. A Stream route on
  an H1C connector therefore buffers exactly as today.

Why not infer from the handler type: the synchronous contract has no
observable "will read" signal, and treating every route as streaming would move
the head-time 413 to a mid-read defect and break drain/keep-alive assumptions
for legacy handlers. Opt-in keeps `Buffer`/`Discard` the default.

## Handler-visible shape

On a `Stream` route the handler receives a normal `Request` whose `body` is
`Body.fromStream(...)` over a one-shot pull cursor:

- `body.length` is `None` (the wire length is not known without reading); the
  declared length remains available as the `content-length` header.
- `body.toStream.runForeach` / `runCollect` / `toChunk` / `text` work. A
  blocking terminal parks the stream's virtual thread in the cursor until the
  next DATA frame, which is allowed: the handler already owns that thread.
- The stream is one-shot: a second read after `End` returns nothing. Buffer
  bodies stay re-runnable. Documented migration caveat.
- `Expect: 100-continue` does not exist in H2; no interim is emitted.

A typed `BodyCursor` (the `body-api` prototype) is the ergonomic follow-up. It
needs a new API type and is deliberately not forced through `Handler`.

## Pull/demand contract

One pull = one DATA frame payload:

```
handler terminal read -> cursor.next()
  pop a prefetched frame, else poll the mux queue, else park ~1ms (existing awaitFrame shape)
  DATA: cap check, length check, deliver Chunk; on END_STREAM -> End
  HEADERS (trailers): must be END_STREAM -> End; names dropped (unchanged)
  WINDOW_UPDATE: ignored (send-window traffic is not body data)
  mux error (peer RST/close): terminal read failure
```

- Demand is one frame. There is no fiber, queue or callback per chunk; the
  handler's own virtual thread is the only consumer (the mux single-consumer
  contract).
- `demand` for a pull is bounded by the frame the peer already sent. The receive
  window, not the handler, is what tells the peer to stop.
- The cursor polls only what the mux already holds at the pull (`receive()` is
  a non-blocking poll) and parks the handler's virtual thread when the queue is
  empty. There is no look-ahead thread and no per-chunk fiber or virtual
  thread; `Body.fromStream` wraps the cursor in one `Stream.fromIterator`.

## Backpressure: credit at pull, connection kept alive

The enforced receive windows stay in `FlowController`; the send site stays
`H2Connection.writeWindowUpdates`. The split for a `Stream` stream is:

| bytes | credited when | why |
|---|---|---|
| per-stream window | when the handler pulls the frame (`onStreamingDataPulled`) | a slow consumer stops the peer at its advertised 64 KiB instead of filling the 256-frame mux queue; no RST is needed |
| connection window | when the frame is queued for a stream already marked streaming (`onStreamingDataArrived`), or claimed at the cursor's first pull for frames queued before the mark | one slow stream must not drain the shared connection window and stall siblings |

Consequences:

- Retained receive memory for one streaming request is bounded by the stream
  window (default 65535 bytes) plus at most one frame, independent of body size.
  The queue bound (256 frames) is never approached by bytes: the window is
  smaller than 256 × 1-byte frames only for a pathological trickle, and the
  existing `offerInbound` shed remains a last resort for a handler that never
  pulls.
- The peer sees a normal, legal window stall and completes when it pulls; no
  `RST_STREAM` is produced by slow consumption.
- Siblings keep receiving because connection credit is not consumer-paced.
- Marking is a volatile per-stream flag. The cursor marks the stream, then drains
  whatever the mux already queued before invoking the handler. A frame that the
  reader queued before the mark but that the cursor did not drain is counted as
  "uncredited"; the cursor claims it (connection level) on the next pull or when
  the stream is released. No byte is credited twice: it is either credited at
  arrival or claimed from the uncredited counter, never both.
- `Buffer`/`Discard` never set the flag and never read the counter, so their
  byte-for-byte credit accounting is unchanged.

## 413 / Expect / trailers under streaming

| case | Buffer today | Stream |
|---|---|---|
| declared `content-length` over `maxRequestBodySize` | drain, then `RST(FLOW_CONTROL_ERROR)` before handler | same; decided at the head, before the handler |
| malformed/conflicting `content-length` (`-1`) | `RST(PROTOCOL_ERROR)` | same |
| body crosses the cap mid-stream | `RST(FLOW_CONTROL_ERROR)` at the crossing byte, bytes never retained | identical: the cursor checks before returning the chunk |
| declared vs received mismatch at END_STREAM | `RST(PROTOCOL_ERROR)` | identical |
| trailing HEADERS | must carry END_STREAM; names dropped | identical; a frame without END_STREAM is reset by `H2StreamMachine` before it reaches the queue |
| `Expect: 100-continue` | not an H2 concept | not an H2 concept |

`413` as a response remains an H1 concept. H2's cap contract is the reset code,
unchanged; a stream handler never receives an over-cap byte.

## Abort, RST, deadline, drain

- Peer `RST_STREAM`: the mux closes; a blocked/future pull observes the terminal
  mux error and the read fails. No echo RST is written (unchanged machine rule).
- EOF / connection shutdown: same terminal mux error path; the handler read
  fails, the stream/connection teardown is unchanged.
- Body time-to-complete (`bodyTimeoutMs`) stays armed until the cursor reaches
  `End`, not merely until dispatch starts, so a dripped body is still reset with
  `CANCEL`. The per-pull deadline check in `awaitFrame` is reused.
- Request timer (`requestTimeoutMs`) is unchanged: it covers handler + body and
  resets with `CANCEL`.
- Response-first dispose (implemented for HTTP/2): when the handler returns
  before the peer's `END_STREAM`, the complete response is written first and the
  remaining upload is then cancelled with `RST_STREAM(NO_ERROR)` (RFC 9113
  section 8.1). Nothing is drained, so a refused body costs no receive memory
  and no bandwidth. The body timer is cancelled before the response frames so
  its `CANCEL` cannot race them, and the connection stays usable for siblings.
  HTTP/1.1 keeps drain-before-response because it has no per-message reset; an
  H1 handler that ignores the body still leaves the connection framed.
- `RST` codes are byte-identical: cap `FLOW_CONTROL_ERROR`, length
  `PROTOCOL_ERROR`, body timeout/timer `CANCEL`, queue shed
  `ENHANCE_YOUR_CALM` (last resort only).

## Migration

1. Nothing changes unless a route calls `.streamBody`.
2. Default routes keep: read before dispatch, `body.length` known for
   chunk-backed bodies, head-time cap/413 behavior, discard-on-reject.
3. A Stream route on H1 currently buffers (documented); H1 streaming is its own
   increment on the same route switch.
4. Rollback is removing `.streamBody`; no wire change for Buffer routes.
5. A Stream handler must consume what it needs before returning: the engine
   drains the unread remainder (retaining nothing) before writing the response,
   so the live request body cannot be passed through to the response body. This
   keeps the handler-completes-after-body invariant that Buffer routes already
   have; an echo should copy the bytes it read into a materialized response.

## First increment (this stack)

- `Route.BodyMode` + `Route#streamBody` (additive).
- `EngineDispatch` policy mapping.
- `H2RequestBody` one-shot pull cursor: cap/length checks, trailers,
  abort/timeout, single `Stream.fromIterator` adapter for `Body.fromStream`.
- `FlowController`: streaming flag, connection-at-arrival credit, uncredited
  pre-mark counter, stream-at-pull credit, release true-up.
- `H2Connection`: `offerInbound` reports queued/dropped; DATA queued for a
  streaming stream credits the connection window immediately.
- `H2Transport`: head decision before body read; Stream route builds the cursor
  body; drain on dispose; all Buffer/Discard code paths untouched.
- Tests and allocation evidence (see the evidence doc).

## H1 streaming (same route switch)

`Route#streamBody` now selects `BodyPolicy.Stream` on HTTP/1.1 too. The decoder
gains a pull seam instead of a second read path:

- `H1Decoder` stops at a `Stream` head and exposes `pullBody(): BodyPull` plus
  `feedStreamingBody(bytes)`. The existing request state machine, the
  `H1BodySink`/`H1MachineSink` events, the framing checks, the retention bound
  and the connector cap are the *same* ones the buffered path uses; only the
  output changes (one de-framed chunk instead of an accumulated body).
- `H1RequestBody` is the cursor: it pulls the decoder, reads the socket on
  `NeedMore`, and turns limit/malformed/EOF failures into `BodyReadFailure`
  values that `EngineDispatch.invokeHandler` rethrows (so the transport maps
  them to 413/400/close instead of a defect-handler 500).
- The handler runs on the connection's virtual thread, so a pull is a blocking
  socket read, not a fiber or a queue. There is no look-ahead: the peer is
  stopped by TCP backpressure, and receive memory is one read buffer plus one
  chunk.
- After the handler returns, an unread remainder is drained so keep-alive
  framing matches the buffered path. A body failure discovered by that drain is
  answered with the status the buffered path would have used (413/400), and a
  vanished peer just closes.
- `Expect: 100-continue` is answered before dispatch (the head decision already
  knows a body is pending), and pipelined requests after a streamed body are
  decoded from the leftover buffer before another socket read.

## Typed request/body API (additive)

`zio.http.body` now ships the typed surface from the body-api spike, without
touching `Handler`, `Request`, `Response` or `Routes` signatures:

- `TypedRequest[HasBody | Bodyless]` with an explicit body state. A body-carrying
  handler returns `BodyResult`, which can only be produced by a `Drained` token
  (`cursor.readAll()`/`cursor.text(limit)`/`cursor.drain()`) or by
  `request.discard(response)`. `respond` is only available on `Bodyless` and on
  the `Drained` token; the gates are unsatisfiable implicits, so an inferred
  helper cannot bypass them.
- `BodyCursor` is one-shot: `next(): Read`, `readAll()`, `text(limit)`,
  `drain()`. A body-read failure is a `BodyReadException`
  (`BodyLimitExceeded` -> 413, other -> 400), never a value, and the typed
  adapter maps it to a response instead of a defect-handler 500.
- `handler(typed)` works through the existing `ToHandler` conversions. The
  resulting `Handler` is the private `Handler.TypedBody` shape: the engine
  pattern matches it and hands it its live `BodySource`. On buffered routes (or
  non-streaming engines) `TypedBody.handle` falls back to the materialised
  request body, so a typed handler is always runnable.
- Typed handlers pair with `.streamBody` on the route for true early rejection;
  without it the body is already buffered and `discard` has no wire effect.

## Per-route streaming limits

`Route#streamBody(maxBytes)` sets a route-level limit; the plain `streamBody`
keeps the connector's `maxRequestBodySize`. `Route` grows one additive,
defaulted field (`bodyLimit: Option[Long]`, `private[http]`); `Routes`, `Handler`,
`Request` and `Response` are untouched, and `Route(pattern, handler)` keeps its
exact call shape. The effective limit is `min(connector cap, route limit)`:

- HTTP/1.1: a declared `Content-Length` over the limit is answered `413` at the
  head, before the handler, and the connection closes; a chunked/undeclared body
  is stopped by the cursor at the first chunk whose cumulative bytes cross the
  limit, also `413`. The handler never sees an over-limit chunk.
- HTTP/2: a declared over-limit body is drained (so the reset cannot race
  trailing DATA) and reset with `RST_STREAM(FLOW_CONTROL_ERROR)` before the
  handler, exactly like the connector cap; a chunked body resets at the crossing
  frame. The connection survives for siblings.
- A limit applies only to a `Stream` route; buffered routes keep the connector
  cap and the head-time materialisation.

## Follow-ups (not this stack)

- Request trailers surfaced to the handler (needs a `Request` model change).

## Test plan

New `H2StreamingRequestBodySpec`:

1. chunk-boundary invariance (one DATA frame vs many).
2. first bytes reach the handler before the last frame (handler-side latch).
3. slow consumer: peer window stops, no RST, sibling stream completes.
4. oversize cap mid-stream: `RST(FLOW_CONTROL_ERROR)` at the crossing byte,
   connection survives.
5. abort/EOF while a handler is reading.
6. trailers end the stream; names are dropped; bad trailers reset.
7. connection remains usable after a streamed body (next stream).
8. Buffer routes keep a materialized body (`length` known) and Stream routes
   report `length == None`.

Frozen suites re-run unchanged: `H2BodyBoundSpec`, `H2HardeningMatrixSpec`,
`StreamingEdgeSpec`, `H2ConnectionSpec`, `H2TransportCoverageSpec`,
`H1RequestSmugglingSpec`, `H1TransportLimitsSpec`.
