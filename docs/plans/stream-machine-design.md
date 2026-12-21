# One stream machine for H1 and H2 (design 6, as built)

## Objective

Express the inbound half of an HTTP stream once — as a pure, total state
machine — and treat H1's `Content-Length`/chunked framing as the degenerate case
of the RFC 9113 stream lifecycle plus flow control.

The spike proved the shape; the `sm058-*` stack wired it into both engines. This
document is now the **as-built** description: who owns what, what the machines
decide, what deliberately stayed in the engines, and where the implementation
deviates from the original design.

Status: adopted. `H1Transport` feeds `H1StreamMachine` through the
`H1MachineSink` SPI; `H2Connection`/`H2Transport` feed `H2StreamMachine` through
`H2StreamLifecycle`. The machines decide protocol legality; every socket,
thread, lock, clock and byte on the wire still belongs to an engine.

## As built: ownership map

| concern | owner |
|---|---|
| H1 framing legality (`Content-Length` vs chunked, duplicates, unknown codings), body caps, chunk-size/chunk-data agreement, trailer announcement and bounds, `Expect: 100-continue` legality, 413/417/400 mapping | `H1StreamMachine`, fed by `H1MachineSink` from the decoder's body events |
| H1 request lifecycle effects (`Continue100`, `EndStream`, `Trailers`, `Respond`, `CloseConnection`) | `H1StreamMachine` `Out`, applied by `H1Transport` |
| H2 inbound framing/classification (initial vs trailer HEADERS), remote `END_STREAM`, per-stream phase, local end | `H2StreamMachine`, through `H2StreamLifecycle` |
| H2 request-body streaming/prefetch, effective limit, reset codes on cap/mismatch | `H2Transport` + `H2RequestBody` (policy shared via `BodyDeliveryPolicy`) |
| H1 head-first routing, body policy (`Buffer`/`Stream`/`Discard`), demand-sized reads, sequential turn loop, keep-alive | `H1Transport` + `H1Decoder` + `H1RequestBody` |
| H1 byte scanner, header/line parsing, `Host`/`Expect` validation, chunk CRLF scanning, adaptive read buffer, demand-capped streaming slices | `H1Decoder` |
| Connection framing loop, preface, SETTINGS, `highestStreamId`, GOAWAY, mux capacity and `isClosed` | `H2Connection` |
| HPACK decode order (reader thread) and encode order (write lock), CONTINUATION assembly and its caps | `H2Connection` + `hpack` |
| PRIORITY (ignored), RST tolerance bookkeeping for closed streams | `H2Connection` |
| Timers: idle, header-fragment, body time-to-complete, whole-request | `H2ConnectionControl` (Loom virtual threads, shared write lock) |
| Inbound queue backpressure / shedding a stream that stops draining | `H2Connection.offerInbound` |
| Receive windows (charged, enforced, credited) and their thresholds | `FlowController`, emitted by `H2Connection.writeWindowUpdates` |
| Send windows (connection + stream) and the park | `FlowController.consumeSendWindow`, driven by `H2Transport` |
| Response encoding, framing headers, chunked body writing, SSE flush, access log | `H1Transport` / `H2Transport` (`StreamSender`) |
| TLS/ALPN selection, listener, sockets, virtual threads | `TcpListener` and the engines |

Two rules keep the split honest:

1. **One inbox per stream.** A stream's machine is fed from exactly one place
   per direction: the connection reader for inbound frames
   (`H2StreamLifecycle.onInbound`), the stream's own handler thread for the
   local end (`onLocalEnd`). `AtomicReference` `updateAndGet` makes the pure
   transition safe to re-run on a CAS retry.
2. **Machines decide, engines write.** No `Out` writes a byte. `Out` is an
   ordered effect list the driver applies; the machine has no socket, lock,
   clock or thread.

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
| receive window consumed | `Out.WindowUpdate(n)` | modelled, but not used in production (`autoWindowUpdate = false`; `FlowController` owns the wire credit) |

Phases are exact: `Idle` before HEADERS, `Open` after non-END_STREAM HEADERS,
`HalfClosedRemote` on peer END_STREAM, `HalfClosedLocal` after the response,
`Closed` when both are done or on RST/EOF. A GOAWAY whose `lastStreamId` covers
the stream sets `draining`; the stream stays open until EOF. A GOAWAY below the
id fails the stream with `REFUSED_STREAM` and closes the connection.

`demand` is bounded by the receive window, the body cap and one frame.
`sendDemand` is bounded by both send windows and one frame; `0` is exactly the
`FlowController.consumeSendWindow` park condition.

## Receive flow control: ownership and thresholds

The machine models a receive window, but the **production** window is owned by
`FlowController`, because credit has to be granted from a single accounting
site that survives across batches and streams:

| step | where | detail |
|---|---|---|
| advertise | `H2Connection.settingsFor` | `INITIAL_WINDOW_SIZE` from `Http2Config` (default 65535); no connection-level `WINDOW_UPDATE` at setup |
| enforce on arrival | `H2Connection.chargeInboundData` → `FlowController.onDataReceived` | padded wire length (`payload + padLength + 1`); stream overrun → `RST_STREAM(FLOW_CONTROL_ERROR)`, connection overrun → `GOAWAY(FLOW_CONTROL_ERROR)`; windows clamp at zero, never negative |
| record on classification/dequeue | `H2RequestBody` (`readAll` for prefetch, `next` for streaming), `H2Connection.discardClosedStreamData`, `FlowController.onStreamingDelivery` / `onDataDequeued` / `onStreamingDataPulled` | bounded delivery modes: connection credit is classified at enqueue for streaming/buffered streams (or claimed into the pool on streaming mark/teardown for undecided frames), per-stream credit is consumer-paced at pull/dequeue so a slow handler stops only its own stream |
| claim an increment | `FlowController.takeStreamCredit` / `takeConnectionCredit` | half a window: 32768 per stream (clamped to the advertised window, so a configured window smaller than 32768 still credits) and 32768 at the connection level; the window is restored **when the increment is claimed**, before the write |
| write it | `H2Connection.writeWindowUpdates` | one lock acquisition and one flush for the whole dequeue batch; the single WINDOW_UPDATE send site |

Three invariants fall out and are pinned by tests:

1. **Bounded write amplification.** At most one per-stream `WINDOW_UPDATE` per
   dequeue batch and one per 32768 bytes; a peer that fragments a body into
   1-byte DATA frames gets one credit frame per ~32768 DATA frames
   (`H2WindowUpdateFloodBoundSpec`).
2. **No stall.** A compliant peer always holds at least half a window of
   allowance; the longest a due increment can wait is one dequeue batch, because
   the read loop emits at batch end before it blocks again. The 1 MiB upload
   over 16 KiB frames (`H2UploadBeyondAdvertisedWindowSpec`,
   `H2WindowUpdateLoadSpec`) and the 256 KiB 1-byte trickle both complete.
3. **No credit after the stream's end.** A batch that carried the peer's
   `END_STREAM` emits connection credit only; the stream's remaining credit is
   already in the connection pool, so nothing is lost and no per-stream
   `WINDOW_UPDATE` follows a half-closed(remote) stream.

The connection window is the RFC default 65535 as seen by the peer (no setup
frame), so connection credit fires at 32768 — half of what the peer can spend —
while 1 MiB is only the *tolerance* ceiling for a non-compliant peer. Feeding
that pool from per-stream emissions (the first implementation) deadlocked as
soon as every stream stayed under its own half-window threshold: see
`docs/plans/load-evidence.md`.

`FlowController` also owns the inbound-queue bound's counterpart on the reader
side: `H2Connection.offerInbound` waits for queue space (bounded, spin then
park) instead of failing the connection when a peer spends a byte window on
many small frames, and sheds only that stream with `ENHANCE_YOUR_CALM` if the
handler never drains it.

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
| **window exhaustion** | read window is the retention bound | `FlowController` parks the writer on the send side and credits the receive side at half-window batches | send window modelled by the machine; receive window owned by `FlowController` (machine window stays unlimited) |

## Error model

`StreamError` has two values:

```scala
final case class H1(error: H1Error) extends StreamError            // h1Status: 417/413/400
final case class H2(code: H2Error.Code, scope: ErrorScope, message: String)
```

`ErrorScope.Stream` produces `RST_STREAM`; `ErrorScope.Connection` produces
`GOAWAY` plus close. The H1 machine emits `Respond(status)` plus
`CloseConnection`; `H1MachineSink.statusOf` derives the same status mapping
from `StreamError.H1.h1Status`:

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
    head; a chunked body is rejected on the byte that crosses the cap (see
    deviation 4), not after the terminal chunk.
17. Adaptive read buffer (1 KiB → 64 KiB) and the per-connection retention
    bound remain driver-owned, and each read is demand-gated: its length is
    `min(buffer, retention room, H1StreamMachine.demand)` (plus the route's
    remaining body allowance on a streaming pull), never the buffer alone.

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

Machine specs, unchanged by the adoption:

| spec | what it pins |
|---|---|
| `H1StreamMachineSpec` (37 tests) | bodyless, fixed, chunked, trailers (bounds and announcement), 100-continue, abort/EOF, oversize, all `H1Framing.resolve` rejections, demand, idempotent close |
| `H2StreamMachineSpec` (31 tests) | RFC phases, half-close both ways, content-length rules, send/receive windows, trailers, RST/EOF/GOAWAY, connection-scope errors, idempotent close |
| `StreamMachineModelSpec` (6 tests) | 6 states × 14 events per protocol are defined and terminal-safe; determinism; close absorption; split-invariance properties |

Adoption and receive-flow-control specs added by the stack:

| spec | what it pins |
|---|---|
| `H1BodySinkEventsSpec` (h1-codec) | every decoder body event fires once per scanned unit; the default sink reproduces `H1Request` byte-for-byte |
| `H1MachineSinkAdapterSpec` | event → `In` → `Out` → sink decision round-trip |
| `H1StreamingBodySpec`, `H1MachineSmugglingGuardSpec`, `H1MachineLifecycleSpec` | incremental H1 bodies, the smuggling corpus through the machine path, and `Continue100`/`EndStream`/`Trailers`/`Respond`/`CloseConnection` applied from `Out` |
| `H1DemandGatingSpec` (8 tests) | demand-sized H1 reads over a trace stream, per-route limit read cap, chunk-demand slices, prefetch reads, pipelined pairing after a streamed body, and a live slow-consumer backpressure/resume without RST |
| `H2MachineOutboundAdoptionSpec` | response + terminal trailers lifecycle with the machine deciding the local end |
| `H2ReceiveWindowAccountingSpec` | charged at wire size, windows clamp at zero, credit ≤ consumed, reset true-up; streaming/buffered delivery split pinned by `FlowControllerStreamingCreditSpec` |
| `H2WindowUpdateEmissionSpec` | the wire side: half-window credit, setup has no connection WU, no per-stream WU after `END_STREAM` |
| `H2UploadBeyondAdvertisedWindowSpec` | 1 MiB upload completes against a window-honouring peer (the 64 KiB stall stays fixed) |
| `H2WindowUpdateFloodBoundSpec` (3 tests) | 256 KiB 1-byte trickle completes; WU : DATA amortisation bound; no per-stream WU after `END_STREAM`; credit threshold never exceeds the advertised window |
| `H2WindowUpdateLoadSpec` (2 tests) | reproducible 1 MiB single-stream and 8 × 1 MiB concurrent-stream evidence (numbers in `docs/plans/load-evidence.md`) |

`serverLoom` at this tip: **787 tests**, 0 failures (4 ignored).

Head-only H1 cases are cross-checked against `H1Framing.resolve` as an oracle,
so the machine and the shipped codec cannot drift on framing without a test
failure.

Commands:

```bash
./mill 'serverLoom.jvm[3.9.0].test.testForked'
./mill 'h1Codec.jvm[3.9.0].test.testForked'
./mill mill.scalalib.scalafmt/checkFormatAll
```

## What mapped cleanly

- H1 framing resolution: the machine calls the real `H1Framing.resolve` and the
  real `H1Limits`/`H1Error` types; no copy of the rules.
- Fixed and chunked body accounting, trailer validation, `Expect` handling and
  the 413/417/400 mapping — applied to the wire through `H1MachineSink`.
- H2 phases, half-close, RST/EOF/GOAWAY and content-length rules.
- Send-window accounting and the `0` demand/park condition.
- Backpressure as a single integer, independent of the driver (blocking Loom
  read vs future event-loop interest change).
- Receive-side credit: the machine's window model was the right shape, but the
  enforced window and the WU send site stayed in `FlowController` /
  `H2Connection` (see the receive-flow-control section above) because one
  accounting site has to span batches and streams.

## What did NOT map

1. **Header/line parsing and transport syntax.** Request-line grammar, header
   bytes, obs-fold, `Host`/absolute-form agreement, line/header bounds, chunk
   CRLF scanning and the adaptive read buffer stay in `H1Decoder`.
2. **Error containment is asymmetric.** H1 has one implicit stream, so every
   framing error is connection-fatal; H2 errors are stream-local RSTs. The
   shared `Out` can express both, but a single policy cannot: H1 will always
   close where H2 resets.
3. **Inbound H2 flow control is not machine-owned.** `FlowController` owns the
   enforced receive windows and `H2Connection.writeWindowUpdates` is the only
   emission site; the machine's own `receiveWindow` stays unlimited so the two
   do not double count. See "Receive flow control: ownership and thresholds".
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
   `Request` model has nowhere to put them; the transport drops them and
   handlers do not receive request trailers (decision A,
   `docs/plans/issues/request-trailers.md`). That is unchanged.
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

## Increments that produced this state

| increment | bookmark | what it landed |
|---|---|---|
| 1 | `sm058-01-h2-rst-drain` | DATA for a reset/removed stream is dropped and connection-credited instead of failing the connection |
| 2 | `sm058-02-h2-rx-windows` | enforced receive windows: charged at wire size on arrival, credited at dequeue, 1 MiB connection tolerance |
| 3 | `sm058-03-h2-window-update` | the WINDOW_UPDATE send site (`H2Connection.writeWindowUpdate`), half-window credit, no WU after `END_STREAM` |
| 4 | `sm058-04-h2-machine-rx` | `H2StreamMachine` decides initial-vs-trailer HEADERS, remote `END_STREAM` and DATA events (`H2StreamLifecycle`) |
| 5 | `sm058-05-h2-machine-tx` | `H2StreamMachine` decides the local end; `H2Transport` applies the response/trailer effects |
| 6–8 | `sm058-06/07/08-h1-*` | `H1BodySink` SPI, machine-owned framing/caps on the read path, machine-applied `Continue100`/`EndStream`/`Trailers`/`Respond`/`CloseConnection` |
| 9 | `sm058-09-h2-wu-flood-load` | per-batch WU coalescing (one lock, one flush), connection credit fed at dequeue, bounded inbound-queue backpressure instead of a connection error, load evidence |
| 10 | `sm058-10-docs-teardown` | this document at as-built state; deferred work filed as issues |

What remains in the engines is deliberate, not unfinished: the connection
frame loop, HPACK encode/decode order, CONTINUATION assembly and caps,
PRIORITY, timers, mux capacity/`isClosed`, the receive windows and their single
WU send site, response encoding (framing headers, chunked writing, SSE flush)
and every socket/thread concern.

## Known deviations (as built)

1. **DATA on a never-opened stream is connection-fatal.** RFC 9113 section 5.1
   leaves such a stream "idle" and the connection cannot account for the bytes,
   so `H2Connection` raises a connection error. DATA for a stream that *was*
   opened and is now closed/reset is dropped and connection-credited.
2. **No connection-level WINDOW_UPDATE is sent at setup.** The peer sees the
   RFC default 65535, so connection credit fires at 32768 rather than at half of
   the 1 MiB tolerance ceiling. Announcing 1 MiB at setup would add a frame to
   every connection and change the wire for existing flows.
3. **Connection credit threshold is 32768, stream threshold 32768.** The stream
   threshold is clamped to the advertised window (a configured
   `INITIAL_WINDOW_SIZE` below 32768 credits at that window instead of never),
   so no configuration can hold a permanently zero window.
4. **H1 chunked body over the cap on a discard route is 413 at the crossing
   byte.** The machine applies `maxRequestBodySize` to decoded chunk data while
   the body is being discarded, so the rejection lands on the byte that crosses
   the cap rather than after the terminal chunk. Streaming served routes have
   the same crossing-byte semantics through the cursor pull budget; only the
   declared-`Content-Length` case is rejected at the head.
5. **The machine's receive window is unlimited in production.**
   `H2StreamLifecycle.open` keeps `receiveWindow = Long.MaxValue` and
   `autoWindowUpdate = false`; `FlowController` owns the enforced windows and
   `H2Connection.writeWindowUpdates` is the only emission site. Letting both
   account would double count and create a second WU site from a pure machine.
6. **H2 204/304 response bodies are still not suppressed.** That is response
   policy, not inbound framing; H1 suppresses it in `H1Transport.writeResponse`,
   H2 does not. Unchanged by the adoption.
7. **H1 demand is enforced by the driver.** `H1StreamMachine.demand` is the
   read-size contract: `H1Transport` sizes socket reads from it and `H1Decoder`
   caps streaming slices by it, bounded by the read buffer, retention room and
   route body allowance (see `docs/plans/issues/h1-demand-gating.md`). Head and
   trailer reads still use the full buffer because demand is `0` there.

H2 request bodies now stream by default through `H2RequestBody` and
`FlowController` (with small declared bodies prefetched by
`BodyDeliveryPolicy`); see `docs/plans/h2-streaming-request-bodies-design.md`.

## Deferred work

Filed as issue notes, each stating scope, why it is deferred and what would
have to change:

- `docs/plans/issues/request-trailers.md` — decision A: keep validating and
  dropping request trailers; handlers do not receive them (revisit with option
  B first if a concrete use case appears).

`docs/plans/issues/h1-demand-gating.md` is resolved: `H1StreamMachine.demand` is
now the H1 read-size and streaming-slice contract (`H1DemandGatingSpec`).

Two behaviours are documented rather than deferred because they are
intentional: H1's connection-fatal framing errors (single implicit stream) and
the connection-fatal treatment of DATA on a never-opened stream id.

## Dead code: removed and kept

Adoption moved enough code that a few paths became unreachable. Removed only
what is provably uncalled, with the full matrix re-run afterwards:

| removed | why it was unreachable |
|---|---|
| `H2Connection.flushOutput` | the last caller was the per-connection writer thread that response DATA writes replaced; it has no remaining reference |
| `H2Connection.toUnit` (in `sm058-09`) | replaced by the null-based `offerError` probe, which the inbound-queue backpressure loop needs on a hot path without allocating an `Option` per frame |

Kept, with the reason:

| kept | why it is not dead |
|---|---|
| `H1Decoder.bodyBuffer` / `trailerSectionBytes` | the decoder still assembles the chunk it emits for the emitted `H1Request`; the machine sink decides legality, not the byte buffer |
| `RequestBodyException` (public) | thrown by `H1RequestBody`/`H2RequestBody` and mapped by each transport to the protocol outcome (413/400/close or reset); one public error contract shared by both protocols and not a duplicate of `StreamError` |
| `H2Transport` body-cap and declared-length checks | the machine runs with `maxBodyBytes = Long.MaxValue` because `Connector.maxRequestBodySize` is enforced, with the exact reset codes, while the body is read; enabling it in both places would double-report |
| `H2StreamMachine`'s `receiveWindow` / `autoWindowUpdate` / `Out.WindowUpdate` | the machine's window model is part of its tested contract (`H2StreamMachineSpec`) and the opt-in path for a future driver; production keeps it unlimited so it cannot double count with `FlowController` (see known deviations) |
| `H1BodySink.demand` / `H1MachineSink.demand` | the machine's demand is the H1 read-size and streaming-slice contract, consulted by `H1Transport` and `H1Decoder`; `H1BodySink.demand` defaults to unbounded for the codec's strict assembling sink |
| `FlowController` send side | still the outbound window owner and park for response writes; `sendDemand` adoption is not part of this stack |

Two duplicate-looking rules that stay duplicated on purpose: H1's
`H1Framing`/`H1Limits` are *shared* with the machine (one policy, two callers),
and the H1 status/reason mapping is now single-sourced through
`StreamError.H1.h1Status` — `H1Transport.statusFor` was already deleted in the
lifecycle increment.

## Public surface

`zio.http.stream` stays `private[http]`. The spike's review question ("publish
it?") was answered no: publishing would make `Out` a wire-effect API before
H1's connection-fatal asymmetry and the receive-window split are settled, and
would expose incidental state (`chunksStarted`, `inChunk`, `sawTerminalChunk`)
that is deliberately not part of any contract. `demand` remains **bytes**, not
frames: bytes let a blocking Loom read and an event-loop interest change agree,
frames would leak the protocol into the driver.
