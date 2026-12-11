# One stream machine for H1 and H2 (design 6 spike)

## Objective

Prove that the inbound half of an HTTP stream can be expressed once — as a pure,
total state machine — and that H1's `Content-Length`/chunked framing is the
degenerate case of the RFC 9113 stream lifecycle plus flow control.

This spike delivers:

- `zio.http.stream.StreamMachine` with `onFrame`, `demand`, `isClosed`, plus an
  explicit `onLocalEnd` for the response half.
- `H1StreamMachine` and `H2StreamMachine`: pure implementations with no socket,
  thread, clock or lock.
- A differential corpus that feeds today's H1 framings and H2 frame sequences
  through the machines and asserts today's terminal phases and errors.
- Model/property tests that cross every reachable `(state, event)` pair.

Non-goals: rewiring `H1Transport` or `H2Connection`, changing public APIs,
touching response encoding, HPACK, timers, TLS or the Loom listener.

Status: prototype, compile- and test-green, **not wired into either transport**.

## The trait as implemented

`zio-http-server-loom/src/main/scala/zio/http/stream/StreamMachine.scala`:

```scala
trait StreamMachine[S <: StreamState, I <: In, O <: Out] {
  def initial: S
  def onFrame(state: S, frame: I): Transition[S, O]
  def onLocalEnd(state: S): Transition[S, O]
  def demand(state: S): Int
  def isClosed(state: S): Boolean = state.closed
}

final case class Transition[S <: StreamState, O <: Out](state: S, out: List[O]) {
  def error: Option[StreamError] = state.failure
}
```

The design document's `type In; type Out` members became type parameters. The
shape is the same — one machine, two protocol bindings — but type parameters
keep the corpus runner and the exhaustive `(state, event)` table free of
path-dependent types. `onLocalEnd` is the one addition: the document's three
methods model the inbound machine; the response half has to close the local
side without inventing a fake inbound frame.

Contract, enforced by `StreamMachineModelSpec`:

1. `onFrame` is total and pure. It never throws, never blocks, never touches a
   socket or a thread.
2. Terminal states (`Closed`, `Failed`) absorb every event; `onFrame` returns
   the same state with no output. Close is idempotent.
3. `demand` is inbound body bytes wanted next (not frame count). It is never
   negative and is `0` when closed.
4. Errors are values in `state.failure`; no `Either`, `Try` or exception path.
5. `Out` is an ordered effect list. The driver applies it; the machine writes
   nothing.

`StreamState` carries `phase`, `bodyBytes` and `failure`; `H1State` and
`H2State` add protocol fields. `Phase` is shared:

| phase | meaning |
|---|---|
| `Idle` | no head yet (RFC 9113 idle) |
| `Open` | both directions live |
| `HalfClosedRemote` | peer finished, response may be in flight |
| `HalfClosedLocal` | response finished, peer data may still arrive |
| `Closed` | both halves done, clean abort, RST or EOF |
| `Failed` | terminal `StreamError` value |

## H1 mapping: one implicit stream

H1 has no stream id and no half-close frame. The adapter maps:

| wire event | machine event | notes |
|---|---|---|
| request line + header section | `In.H1Head(method, H1Headers)` | framing resolved by the real `H1Framing.resolve` inside the machine |
| `Content-Length: n` body bytes | `In.Data(k)` | the codec already slices exact ranges |
| body reaches `n` | implicit terminal | the machine emits `EndStream`; no `End` event is needed |
| chunk-size line | `In.ChunkSize(size)` | `0` opens the trailer section |
| chunk payload | `In.Data(size)` | must equal the size line |
| chunk CRLF | `In.ChunkEnd` | lower layer validated the CRLF |
| terminal chunk + trailers | `In.EndWithTrailers(fields, bytes)` | empty list for no trailers |
| fixed body truncated | `In.End` | adapter's own completion signal |
| socket EOF | `In.Eof` | quiet close, no response |
| socket error / request timeout | `In.Abort` | quiet close, no response |
| legal `Expect: 100-continue` | `Out.Continue100` | only when the body will be read |
| request trailers | `Out.Trailers(fields)` | delivered, then dropped by `H1Transport` as today |
| framing/limit error | `Out.Respond(status) + Out.CloseConnection` | 400 / 413 / 417, then close |

`demand` is `remaining` for fixed bodies (capped at 64 KiB per read), the
current chunk size while inside a chunk, 64 KiB while waiting for a size line,
and `0` after the terminal chunk.

## H2 mapping: RFC 9113 states plus windows

| wire event | machine event | notes |
|---|---|---|
| request HEADERS | `In.H2Headers(endStream, declaredLength)` | HPACK/CONTINUATION already assembled |
| DATA | `In.Data(bytes, endStream)` | one frame payload |
| trailing HEADERS | `In.H2Trailers(endStream)` | names ignored, as today |
| RST_STREAM | `In.Abort` | mux close, no error, no echo |
| GOAWAY | `In.GoAway(lastStreamId)` | refuse above the last id, drain the rest |
| WINDOW_UPDATE | `In.WindowUpdate(increment, connectionLevel)` | per-stream or connection window |
| EOF | `In.Eof` | quiet close |
| END_STREAM observed | `Out.EndStream` | request complete |
| stream error | `Out.ResetStream(code)` | RST_STREAM |
| connection error | `Out.GoAway(id, code) + Out.CloseConnection` | GOAWAY then close |
| receive window consumed | `Out.WindowUpdate(n)` | only when receive flow control is enabled |

Phases are exact: `Idle` before HEADERS, `Open` after non-END_STREAM HEADERS,
`HalfClosedRemote` on peer END_STREAM, `HalfClosedLocal` after the response,
`Closed` when both are done or on RST/EOF. A GOAWAY whose `lastStreamId` covers
the stream sets `draining`; the stream stays open until EOF. A GOAWAY below the
id fails the stream with `REFUSED_STREAM` and closes the connection.

`demand` is bounded by the receive window, the body cap and one frame.
`sendDemand` is bounded by both send windows and one frame; `0` is exactly the
`FlowController.consumeSendWindow` park condition.

## Special cases

| case | H1 today | H2 today | machine |
|---|---|---|---|
| **HEAD request** | no request-side difference; response suppresses the body and may advertise `Content-Length` | request-side identical; response HEADERS carry `END_STREAM` | inbound mapping is method-agnostic; response policy stays in the driver |
| **204/304** | body suppressed, no `Content-Length` | no special case: a handler body is sent (parity gap) | not an inbound concern; must be a shared response policy |
| **request trailers** | only with chunked and an announced `Trailer`; framing headers forbidden; delivered then dropped | any trailing HEADERS, but must carry `END_STREAM`; names ignored | H1 validates announcement and emits; H2 validates only `endStream` |
| **abort** | quiet close, no response | RST closes the mux, no echo | `Closed`, no failure, no output |
| **EOF mid-body** | quiet close, no 400 | stream closes, no error | `Closed`, no failure |
| **GOAWAY** | no equivalent (`Connection: close` is connection-level) | streams above `lastStreamId` refused, others drain | per-stream `draining` / `REFUSED_STREAM` |
| **100-continue** | sent before the next read, only for a pending body and a non-close rejection | no interim response | `Out.Continue100` |
| **peer RST on closed/unknown stream** | n/a | tolerated via `highestStreamId` bookkeeping | connection-level; outside a per-stream machine |
| **window exhaustion** | read window is the retention bound | send-only `FlowController` parks the VT; no receive window | send window modelled; receive window optional |

## Error model

`StreamError` has two values:

```scala
final case class H1(error: H1Error) extends StreamError            // h1Status: 417/413/400
final case class H2(code: H2Error.Code, scope: ErrorScope, message: String)
```

`ErrorScope.Stream` produces `RST_STREAM`; `ErrorScope.Connection` produces
`GOAWAY` plus close. The H1 machine emits `Respond(status)` plus
`CloseConnection`, reproducing `H1Transport.statusFor` exactly:

- `UnsupportedExpectation` → 417
- `BodyTooLarge`, `RetentionOverflow` → 413
- everything else → 400

No exception is thrown for a protocol condition. `Failed` is a state, not a
stack trace. Drivers decide what to log; the machine stays silent.

## Behaviors the adapter must preserve

### H1

1. Head-first: the header section is routed before body bytes are consumed.
2. Framing from exactly one `Content-Length` or one `Transfer-Encoding:
   chunked`; `TE`+`CL`, duplicate CL (even identical), duplicate TE, unknown
   coding, and `Trailer` without chunked are all rejected.
3. `Content-Length` past the retention bound is rejected at the head as 413.
4. Chunk-size and cumulative chunked bytes past the retention bound are 413.
5. Chunk data must match its size line and end in CRLF.
6. Trailer fields must be announced, must pass name/value/section/count
   bounds, and must not carry `Content-Length`/`Transfer-Encoding`.
7. `Expect: 100-continue` is honoured only for a pending body and a
   non-close rejection; a close-now rejection skips the interim.
8. EOF/IO error mid-message closes quietly with no error response.
9. A malformed message answers 400/413/417 and closes; the decoder is poisoned
   and never reused.
10. Requests are served sequentially in wire order; pipelining pairs head
    decisions with emitted requests in order.
11. Response framing: materialized body → `Content-Length`; unknown length →
    chunked with per-chunk flush; framing headers are stripped and re-derived.
12. `HEAD` (and 1xx/204/304) suppress body bytes; `HEAD` may advertise the
    representation length, 1xx/204/304 must not carry `Content-Length`.
13. `Connection: close` wins over handler keep-alive; the connection ends after
    the turn.
14. No response can follow response framing already on the wire
    (`WriteAborted`).
15. Request trailers are validated and then dropped before the handler.
16. `maxRequestBodySize`: a declared fixed body over the cap is rejected at the
    head; a chunked body is checked after decoding.
17. Adaptive read buffer (1 KiB → 64 KiB) and the per-connection retention
    bound remain driver-owned.

### H2

1. RFC 9113 §5.1 phases, including half-close in both directions.
2. HPACK decoding on the reader thread in wire order; CONTINUATION assembly;
   over-cap or timed-out header blocks reset only that stream with `CANCEL`.
3. Header lists over `maxHeaderListSize` reset with `ENHANCE_YOUR_CALM`.
4. New streams after GOAWAY, or over `maxConcurrentStreams`, are refused with
   `REFUSED_STREAM`; the id is consumed so reuse trips the monotonic check.
5. Declared `content-length` over `maxRequestBodySize`: drain, then
   `RST_STREAM(FLOW_CONTROL_ERROR)`.
6. Malformed/conflicting `content-length` (`-1` sentinel) and a declared vs
   received mismatch reset with `PROTOCOL_ERROR`.
7. `END_STREAM` with a non-zero declared length resets with `PROTOCOL_ERROR`
   (or `FLOW_CONTROL_ERROR` when over the cap).
8. Each DATA payload is accounted before retention; exceeding the cap resets
   with `FLOW_CONTROL_ERROR`.
9. Request trailers must end the stream; names are ignored.
10. HEAD responses are headers + `END_STREAM`, no DATA.
11. Materialized responses split at `maxFrameSize`; streamed responses pull one
    chunk at a time; SSE flushes per event; the final frame is END_STREAM.
12. Every DATA frame consumes both send windows; the 30 s park timeout resets
    with `CANCEL`; window overflow is `FLOW_CONTROL_ERROR`.
13. Response HEADERS are encoded and written atomically under the connection
    write lock so wire order equals HPACK encode order; DATA writes share the
    lock.
14. Peer RST closes the stream with no echo; GOAWAY/EOF shut the connection.
15. Request timeout and body time-to-complete reset with `CANCEL`; header
    timeout resets with `CANCEL`.
16. PRIORITY is ignored; WINDOW_UPDATE/RST_STREAM on known closed streams are
    tolerated; the same frames on never-opened streams are protocol errors.

## Tests

New specs under `zio-http-server-loom/src/test/scala/zio/http/stream/`:

| spec | what it pins |
|---|---|
| `H1StreamMachineSpec` (37 tests) | bodyless, fixed, chunked, trailers (bounds and announcement), 100-continue, abort/EOF, oversize, all `H1Framing.resolve` rejections, demand, idempotent close |
| `H2StreamMachineSpec` (31 tests) | RFC phases, half-close both ways, content-length rules, send/receive windows, trailers, RST/EOF/GOAWAY, connection-scope errors, idempotent close |
| `StreamMachineModelSpec` (6 tests) | 6 states × 14 events per protocol are defined and terminal-safe; determinism; close absorption; split-invariance properties |

74 new tests in total.

Head-only H1 cases are cross-checked against `H1Framing.resolve` as an oracle,
so the machine and the shipped codec cannot drift on framing without a test
failure.

Commands:

```bash
./mill 'serverLoom.jvm[3.9.0].test.testForked'
./mill mill.scalalib.scalafmt/checkFormatAll
```

## What mapped cleanly

- H1 framing resolution: the machine calls the real `H1Framing.resolve` and the
  real `H1Limits`/`H1Error` types; no copy of the rules.
- Fixed and chunked body accounting, trailer validation, `Expect` handling and
  the 413/417/400 mapping.
- H2 phases, half-close, RST/EOF/GOAWAY and content-length rules.
- Send-window accounting and the `0` demand/park condition.
- Backpressure as a single integer, independent of the driver (blocking Loom
  read vs future event-loop interest change).

## What did NOT map

1. **Header/line parsing and transport syntax.** Request-line grammar, header
   bytes, obs-fold, `Host`/absolute-form agreement, line/header bounds, chunk
   CRLF scanning and the adaptive read buffer stay in `H1Decoder`.
2. **Error containment is asymmetric.** H1 has one implicit stream, so every
   framing error is connection-fatal; H2 errors are stream-local RSTs. The
   shared `Out` can express both, but a single policy cannot: H1 will always
   close where H2 resets.
3. **Inbound H2 flow control does not exist today.** `FlowController` is
   send-only and the server never sends a receive-side `WINDOW_UPDATE`. The
   machine models a receive window, defaulted to unlimited so behaviour is
   unchanged; enabling it is new wire behaviour, not a refactor.
4. **H2 204/304 has no body suppression today.** H1 suppresses it in
   `H1Transport.writeResponse`; H2 sends whatever the handler returns. The
   inbound machine cannot fix this; it needs a shared response policy.
5. **Pipelining vs multiplexing.** H1's sequential turn loop and H2's
   per-stream virtual threads are driver shapes, not machine state. The machine
   is per-stream; the H1 driver still owns ordering.
6. **Connection-level lifecycle.** `Connection: close`, keep-alive, GOAWAY
   `lastStreamId`, `highestStreamId`, `maxConcurrentStreams` and the mux
   capacity are connection concerns and stay above/below the per-stream
   machine.
7. **HPACK and CONTINUATION.** Header-block assembly, dynamic-table order,
   the encoded-fragment cap and the header deadline stay in `H2Connection`.
8. **Time.** Request/idle/body/header deadlines are driver-owned. A pure
   machine has no clock, by design.
9. **Trailer forwarding.** H1 validates and emits trailers, but the current
   `Request` model has nowhere to put them; the transport drops them. That is
   unchanged.
10. **H2 RST tolerance bookkeeping.** Tolerating WINDOW_UPDATE/RST on a
    previously opened but removed stream needs `highestStreamId`; a per-stream
    machine cannot know whether a stream ever existed.
11. **H2 response HEADERS write ordering.** HPACK serialization and the
    connection write lock remain transport-owned; they are not per-stream
    state.
12. **Error precedence inside one trailer section.** The H1 decoder validates
    trailer lines one at a time; the machine receives the whole section and
    checks section size/count first. Single-violation cases match; multiple
    simultaneous violations can report a different first error.
13. **`RST_STREAM` codes for local aborts.** Today's timer/flow-timeout paths
    choose `CANCEL`; the machine only reports what the adapter feeds it. The
    code choice remains driver policy.

## Migration plan

### Phase 0 — this spike (done)

New package only. No transport reads it. Tests are the differential harness.

### Phase 1 — H1 body accounting (backend-only, no wire change)

- `H1Decoder` keeps the linear byte scan, header block, `Host`/`Expect`
  validation and limits; it emits `H1Head`, `ChunkSize`, `Data`, `ChunkEnd`,
  `EndWithTrailers` into `H1StreamMachine`.
- Delete the per-message body accumulators and states from `H1Decoder`:
  `RequestState.BodyFixed`, `ChunkSize`, `ChunkData`, `ChunkTrailer`,
  `bodyLength`, `bodyStart`, `bodySeenBytes`, `chunkRemaining`, `dataStart`,
  `bodyBuffer`, `trailerFields`, `trailerCount`, `trailerSectionBytes`,
  `announcedTrailers`, `discardBody`, and the body-assembly half of
  `emitRequest`.
- Keep `H1Framing`, `H1Error`, `H1Limits`; they become the machine's single
  framing policy.

### Phase 2 — H1 driver (no wire change)

- `H1Transport` reads exactly `machine.demand` bytes, applies `Out` values
  (100, trailers, end, respond+close), and drops `hasPendingBody`,
  `sendContinue`, `applyBodyLimit` and the post-decode size check.
- Response writing (`writeResponse`, `writeChunked`, `writeEncoded`) stays
  untouched until a response-side machine exists.

### Phase 3 — H2 request side (backend-only, one deliberate wire change)

- `H2Transport.readRequestBody`, `discardRequestBody`, `checkReceivedLength`,
  `checkEmptyBodyLength` and `declaredContentLength` move into the adapter that
  feeds `H2StreamMachine`.
- `H2Connection` keeps HPACK, mux, CONTINUATION, timers and the frame loop.
- Enable receive flow control as an explicit change: finite window, connection
  window accounting, receive-side `WINDOW_UPDATE`. This is the only step that
  changes bytes on the wire.

### Phase 4 — one error mapping

- Replace `H1Transport.statusFor`/`reasonFor` and the duplicated H2 code
  choices with the `StreamError` mapping. Internal only.

### Phase 5 — cleanup

- Delete `H2Transport.RequestBodyTooLarge` / `RequestBodyLengthMismatch` in
  favour of `StreamError` values (internal types).
- Keep `FlowController` as the outbound window owner until the driver adopts
  `sendDemand`; then it can shrink to a connection-level accountant.

### What can be deleted

- H1 body states and accumulators listed in Phase 1.
- H2 body read/discard/mismatch helpers listed in Phase 3.
- Duplicated status/reason mapping in `H1Transport`.
- Per-stream body-cap and content-length checks currently spread across
  `H2Transport` and `readRequestBody`.

### What must stay

- `H1Decoder`'s byte scanner, header parser, `Host` validation and bounds.
- `H1Encoder`, `H1Transport`'s response writer.
- `H1Framing`, `H1Error`, `H1Limits`, `H1Headers`/`H1HeaderBlock`.
- `H2Connection`'s frame loop, HPACK, mux, `CONTINUATION` assembly and timers.
- `H2Transport`'s response sender, `StreamSender`, SSE path and response HEADERS
  ordering.
- `FlowController`, `EngineDispatch`, `Routes`/`Handler`, all public APIs.
- TLS/ALPN selection, the Loom listener and every socket/thread concern.

## API review notes

### What a user/AI would see if this became public

`zio.http.stream` would expose `StreamMachine`, `StreamState`, `H1State`,
`H2State`, `Phase`, `In`, `Out`, `StreamError` and `Transition`. A user could
reason about protocol lifecycle without reading the transport, which is the
point. An AI would see the exact state fields (`remaining`, `sendWindow`,
`receiveWindow`, `draining`) and could:

- build a third driver, which is desirable, but also depend on incidental
  fields that should stay private (`chunksStarted`, `inChunk`,
  `sawTerminalChunk`);
- treat `Out` as a stable wire-effect API before H1's connection-fatal asymmetry
  is decided;
- infer that `demand` is optional, when it is the only backpressure contract.

Recommendation: keep the package `private[http]` for now. If it becomes public,
publish only `Phase`, `StreamError` and a read-only `StreamState` view, and keep
`In`/`Out` constructors internal so drivers are written against an adapter, not
against raw events.

### Three decisions needed to productionize

1. **Error containment policy.** Does H1 gain a per-request reset (and a
   recoverable 4xx without closing), or does it keep connection-fatal errors?
   This decides whether `StreamError` is genuinely shared or merely a union of
   two policies.
2. **H2 receive flow control.** Enable a finite receive window with
   receive-side `WINDOW_UPDATE` (correct for large uploads, changes wire
   behaviour and needs connection-level accounting), or keep the send-only
   window and document the limit? This is the only phase that changes bytes.
3. **Public surface and demand units.** Publish `zio.http.stream` or keep it
   internal? And is `demand` bytes (chosen here) or frames? Bytes make Loom and
   an event loop agree; frames would leak the protocol into the driver.

### Cost estimate

| work | estimate |
|---|---|
| Phase 1 H1 body extraction + differential tests | 3–5 engineer-days |
| Phase 2 H1 driver adoption | 2–3 days |
| Phase 3 H2 request side | 4–6 days |
| H2 receive flow control (window accounting, WINDOW_UPDATE, tests) | 3–5 days |
| Error-mapping consolidation + cleanup | 2 days |
| Coverage/format/CI stabilization and review | 2–3 days |
| **Total** | **~3–4 engineer-weeks**, or ~2 weeks if receive flow control is deferred |

The estimate assumes the existing tests stay as the acceptance oracle and no
public API changes. The prototype itself is ~800 lines of main code and ~1100
lines of tests; the migration work is dominated by deleting duplicated rules and
proving wire parity, not by new abstractions.
