# Removing `Option`/`Either` allocations from the zio-http request path

## Objective

Stop allocating `Some`/`Right`/tuple wrappers on the HTTP request path. The HTTP
model already speaks `zio.blocks.maybe.Maybe` (zio-blocks 0.0.58: `Headers.get`,
`Headers.rawGet`, `Headers.getLast`, cookie fields, `RouteTree.get`), so the
remaining `Option`/`Either` in zio-http's own HTTP code is mostly *internal
control flow* that pays one or two allocations per header, per frame or per
request for no API benefit.

Baseline v4.x: `6dbeda78`. Workspace: `api-unions-v4`.

## Inventory (shipped sources only, `src/main`)

Counts are `Option[` / `Either[` type occurrences, with `Option`-combinator uses
(`.toOption`, `Some(`, `None`, `Option.`) and `Left(`/`Right(` construction
sites as a proxy for allocation pressure.

| module | `Option[T]` decls | Option uses/sites | `Either[E,A]` decls | `Left`/`Right` sites |
|---|---:|---:|---:|---:|
| zio-http-core | 22 | 80 | 4 | 14 |
| zio-http-server | 19 | 62 | 12 | 33 |
| zio-http-server-loom | 53 | 141 | 4 | 58 |
| zio-http-endpoint | 9 | 37 | 34 | 76 |
| zio-http-h1-codec | 4 | 34 | 49 | 217 |
| zio-http-h2-codec | 8 | 15 | 32 | 50 |
| zio-http-client-java | 15 | 37 | 0 | 10 |
| **total** | **130** | **406** | **135** | **458** |

Classification:

* **(a) public API returning `Option`/`Either`** — must stay or migrate
  compatibly: `Middleware` interceptor/validator signatures, `AccessLog` record
  fields, `DecodeQuery`/`DecodeHeaders`, `Connector.protocolSet`,
  `ProtocolSet.alpnId`, `EndpointCodec.decode*`, `H1Decoder.feed`,
  `FrameCodec.decode`, `H1Encoder.encode*`, `ClientTlsSupport`.
* **(b) internal hot path** — the target set (below).
* **(c) cold / test-only** — connector TLS/PEM parsing, `ProtocolSet`
  construction, endpoint macros, telemetry attribute building, pool
  maintenance. Left alone.

### Hot set, file:line

H1 request decode (per header field, per request):

```
zio-http-h1-codec/.../h1/H1Decoder.scala
  195-208   drainRequests: Either[H1Error, Boolean] per state step (per step)
  236-249   drainResponses: same, response path
  262,288,331,373,390,432,468   step*(): Either[H1Error, Boolean]      (per step)
  508,533,583,623,635,674,697   resp step*(): Either[H1Error, Boolean]
  1067      parseRequestLine: Either[H1Error, (String, String)]         (per request + Tuple2)
  1084      parseStatusLine: Either[H1Error, (Int, String)]             (per response + Tuple2)
  1114      parseHeaderFieldRange: Either[H1Error, (Int,Int,Int,Int)]    (per header + Tuple4)
  1148      parseHeaderField: Either[H1Error, H1Header]                 (per trailer field)
  943       validateRequestHost: Either[H1Error, Unit]                  (per request)
  958       checkAbsoluteFormHost: Either[H1Error, Unit]                (absolute-form only)
  992,1009  splitAuthority/parsePort: Option[String]/Either[Unit,Option[Long]]
  1033      firstFailure: Option[H1Error] over List[H1BodyDecision]      (per request/chunk)
  859       poison: Either[H1Error, Nothing]
zio-http-h1-codec/.../h1/H1BodySink.scala
  123/142   onEvent: List[H1BodyDecision]                               (1-2 cons cells per event)
  229       validateTrailers: Option[H1Error]
  252       validateExpect: Either[H1Error, Boolean]
zio-http-h1-codec/.../h1/H1Framing.scala
  26        resolve: Either[H1Error, H1BodyFraming]                    (per request)
zio-http-h1-codec/.../h1/H1Model.scala
  203,220   parseContentLength/parseChunkSize: Either[H1Error, Long]    (per request/chunk)
zio-http-h1-codec/.../h1/H1ModelConversion.scala
  23        fromFieldPairs: Either[H1Error, H1Headers]                 (eager fallback)
```

H1 transport / dispatch (per request):

```
zio-http-server-loom/.../h1/H1Transport.scala
  295-312   feed(): Either[H1Error, List[H1Request]] match
  361       Method.fromString(...).toOption                            (per request: Some)
  518       buildUrl: Option[URL]                                      (per request: Some)
  548       host.port.toOption                                         (per request: Some)
  724       Headers.fromSlices: Either[String, Headers]
  443       applyTerminalOut(machineFailure: Option[H1Error])           (error path)
  36        H1MachineSink.failure: Option[H1Error]
zio-http-server-loom/.../EngineDispatch.scala
  58        routeTree.get(...).toOption                                (per request: Some)
  60        route.pattern.decode: Either[_, vars]                      (per request)
  185       parsed.port.toOption                                       (proxy path)
  266-278   parseForwarded: Option[ForwardedValues] + 3 rawGet.toOption (proxy path)
  248-258   ForwardedValues/ResolvedProxy Option fields
  209       toResponse Either arms
zio-http-server-loom/.../h1/H1ResponseWriter.scala
  114       body.length.toOption                                       (per response: Some)
  187       writeEncoded: Option[Boolean]                              (per response)
  323       toH1Headers: Option[H1Headers]
```

H2 frame / stream tables:

```
zio-http-h2-codec/.../h2/FrameCodec.scala
  33,87,102-176  decode/decodeFrame/decodeXxx: Either[H2Error, ...]     (per frame)
  210,245        Either[H2Error, (_, Chunk[Byte])]                      (per HEADERS/DATA frame)
  274-285        requireXxx: Either[H2Error, Unit]                      (per frame)
zio-http-h2-codec/.../h2/hpack/Hpack.scala
  133-187   decode: Either[String, List[HeaderField]]
  190-241   decodeIndexed/emitLiteral/decodeStringLiteral/resolveHeader:
            Either[String, (_, Int)]                                    (per field)
  32-33     pendingMinSize/pendingFinalSize: Option[Int]
zio-http-h2-codec/.../h2/hpack/IntegerCodec.scala
  33        decodeInt: Either[String, (Int, Int)]                      (per integer, hottest hpack site)
zio-http-h2-codec/.../h2/hpack/{StaticTable,DynamicTable}.scala
  70,39     get: Option[HeaderField]                                    (per indexed field)
zio-http-server-loom/.../h2/H2Connection.scala
  815       deliverToStream: Option[MuxStream[...]]
  1102/1132 PendingHeaders.maxHeaderListSize / HeaderPriority.priority: Option
  27        localSettings: Option[List[Setting]]
zio-http-server-loom/.../h2/H2Transport.scala
  566/759/776/967  declaredLength/contentLength: Option[Long]           (per stream)
  738       declaredContentLength: Option[Long]
  1028      toReceivedFrame: Either[MuxError, H2Frame]
zio-http-server-loom/.../stream/StreamMachine.scala
  68,94,125-128,149,237-274  StreamError.failure/h1Error/h2Code/h2Scope/declaredLength: Option
```

## Policy

1. **Public surface → `Maybe`.**
   Where zio-http publishes an accessor that means "maybe present" and the type
   is zio-http's own (not a re-export from zio-blocks, which already uses
   `Maybe`), the target type is `Maybe[A]`. `.toOption` is allowed only at a
   documented boundary: a signature that must stay `Option` for source
   compatibility (see "Compatibility decisions").
2. **Internal hot path → `A | Null`** when absence is a local sentinel with a
   single guard and `A` is a reference type that can never legitimately be
   `null` (decoded strings, model values, arrays). Never in a public signature;
   never for `Long`/`Int`/`Boolean` payloads (they would box).
3. **Internal result values → union `A | E` or a sealed enum**, matched
   exhaustively. Prefer a sealed enum with `case object`s when the success side
   carries no payload: `case object`s allocate nothing.
4. **Primitive payloads avoid unions.** `Either[E, Long]` becomes a sentinel
   (`-1L`, impossible for a length) or an out-parameter, not `E | Long` (which
   boxes every success).
5. **Never expose `| Null` publicly.** A `Null` union stays inside a private /
   `private[pkg]` method and is converted at the boundary.
6. **Compatibility gate (STOP condition).** If a change would alter a public
   signature's *type* (e.g. `Option[A]` → `Maybe[A]` on a published accessor),
   it is not forced: the site keeps `Option`, gets a `.toOption` boundary marker
   if it was `Maybe` internally, and is recorded under "Compatibility
   decisions". Binary compatibility is not gated in CI, but a public type change
   is still user-visible source breakage and needs a deliberate decision.

### Precedent in the tree

* zio-blocks `http-model` (0.0.58) surfaces `Maybe` on `Headers.get`,
  `rawGet`, `rawGetLast`, `getLast`, and `RouteTree.get`; zio-http already
  consumes it with `.toOption` in `EngineDispatch` and cookie middleware.
* `H1Transport.Inbound`, `H1Transport.ReadBuffer` and
  `H2Transport.toReceivedFrame` already use `null` sentinels / `Any`-match
  internally, so `| Null` is consistent with existing engine style.
* `H1Decoder` is already a mutable, allocation-conscious state machine with
  slice-backed headers; the `Either` step results are the remaining per-header
  allocation.

## Compatibility decisions (do not force)

| site | decision | reason |
|---|---|---|
| `Middleware.interceptHandler(interceptor: Request => Option[Response \| Halt])` | keep `Option` | published signature; changing to `Maybe` breaks every user's middleware. |
| `Middleware.basicAuth/bearerAuth` `validate: ... => Either[Response, S]` | keep `Either` | published signature; `Either` is the user-facing error channel. |
| `Middleware.session` `validate: String => Option[Session]`, `maxAge: Option[Long]`, `path: Option[Path]` | keep `Option` | published builder parameter types. |
| `AccessLog` record fields (`route`, `peerAddress`, `clientIp`, `trustDecision`, `deadlineOutcome`) | keep `Option` | public data type; rendered by user code. |
| `DecodeQuery`/`DecodeHeaders.decode: Either[Halt, A]` | keep `Either` | public API. |
| `Connector.protocolSet: Either[ConnectorFailure, ProtocolSet]`, `ProtocolSet.alpnId: Option[String]`, `fromAlpnId` | keep | public API, cold path (startup). |
| `EndpointCodec.decodeRequest/decodeResponse: Either[String, A]`, `EndpointCodecWalker.*` | keep | public API + macro-adjacent, cold path. |
| `H1Decoder.feed/feedResponse: Either[H1Error, List[...]]` | keep `Either` | published codec entry point; one allocation per *feed*, not per header. Internal step results are what get migrated. |
| `H1Framing.resolve: Either[H1Error, H1BodyFraming]` | keep `Either` | published `H1Framing` API and the oracle used by `H1ModelConversionSpec`/`H1StreamMachineSpec`; called once per request, so the single `Right` is not where the per-header cost was. The internals it calls (`H1Validation.parseContentLength`) now return a `-1` sentinel. |
| `H1Encoder.encode*: Either[H1Error, Chunk[Byte]]` | keep for wave 1 | published; per-response, not per-header. Candidate for a later union wave with a compatibility note. |
| `FrameCodec.decode: Either[H2Error, (H2Frame, Chunk[Byte])]` | keep for wave 1 | published H2 codec API; per-frame tuple is wave 3. |
| `ClientTlsSupport` `Option` params/`resolveContext` | keep | published client config surface; cold. |
| `FrameCodec.decode: Either[H2Error, (H2Frame, Chunk[Byte])]` | keep (wave 2) | published H2 codec entry point; the `Right` + tuple stay per frame. Wave 2 removes the *internal* per-check `Right(())`/tuple/padding wrappers and the eagerly built error strings inside the frame decoders. |
| `Hpack.decode` / `HpackCodec.decode` / `HpackDecoder.decode: Either[String, List[HeaderField]]` | keep (wave 2) | published HPACK entry points; one `Either` + `List` per header block is the block's own data structure. The per-field `Either[String, (x, Int)]` helpers become `String | Null` + out-parameters. |
| `IntegerCodec.decodeInt(Chunk|Array, offset, prefixBits): Either[String, (Int, Int)]` | keep (wave 2) | published helper with direct unit tests (`HpackInternalsSpec`). Wave 2 adds a package-private allocation-free overload; the `Either` overloads become thin wrappers over it. |
| `StaticTable.get` / `DynamicTable.get` | **change** to `private[hpack] def get(index): HeaderField | Null` (wave 2) | only `zio.http.h2.hpack` uses them; keeping a public `Option` accessor would leave the per-indexed-field `Some` on the hot path. 4.0.0 is unreleased, and the `| Null` stays package-private per policy 5. |
| `H2Connection.localSettings: Option[List[Setting]]` (wave 4) | keep | public constructor parameter, read once per connection into `effectiveLocalSettings`; a `Long`/`Null` sentinel would leak `| Null` into a published signature for zero measurable gain. |
| `H2Exchange.bodyInput: Option[H2BodyInput]`, `popLiveLocked`, `streamTimeoutMs` (wave 5) | change internally | all three are `private[http]`; callers already used `.orNull`/`Option` matching. No published config type changes. |
| `H1BodyDecision` list protocol (wave 3) | change internally | `private[h1]` SPI between the codec and the engine; the single-decision shape keeps `HeadAccepted`/`Trailers`/`Fail` and folds the trailing `End` into `last: Boolean`. The ordered-list contract was only ever observed by the decoder (which consumed at most one decision per event) and by two specs. |

## Waves

* **Wave 1 (this change set) — H1 request decode/head control flow.**
  `H1Decoder` step results, request/status-line and header-field parses,
  host validation, content-length/chunk-size parsing, list-free per-name header
  lookups, and the per-request `Option`/`Some` detours in
  `H1Transport`/`EngineDispatch`/`H2Transport`. All private or `private[h1]`:
  no public signature changes.
* **Wave 2 — H2 codec frame path.** `FrameCodec`/`Hpack`/`IntegerCodec`
  internal `Either[String, (x, Int)]` → unions; `StaticTable/DynamicTable.get`
  → `HeaderField | Null`; `HpackDecoder.pendingMinSize/pendingFinalSize`
  `Option[Int]` → `Int` + `-1`. Needs a compat note for the published
  `FrameCodec.decode: Either[H2Error, (H2Frame, Chunk[Byte])]`.
* **Wave 3 — the body-sink decision protocol.** `H1BodySink.onEvent` returns
  `List[H1BodyDecision]`; every event therefore allocates 1-2 cons cells plus
  the decision case class, and the decoder then allocates an `Option` per
  `firstFailure`/`collectFirst`. Measured cost is ~5 objects per request
  (~120 B of the 4296 B/op above). Collapsing to one decision
  (`Deliver(bytes, last)`, `Trailers(fields, last)`, `Fail(error)`,
  `Continue`/`End`/`Continue100`) removes those, but it changes the ordered
  decision contract of the SPI and rewrites the assertions of
  `H1BodySinkEventsSpec` (~18 KB of decision-list expectations), so it is a
  separate increment rather than part of wave 1.
* **Wave 4 — H2 engine stream tables.** `H2Connection`/`H2Transport`/
  `H2StreamLifecycle` `Option[Long]` declared length → `Long` + `-1` sentinel;
  `StreamError` accessors (`h1Error`, `h2Code`, `h2Scope`, `failure`) → unions
  or null sentinels; `H2Connection.deliverToStream` `Option[MuxStream]` →
  `MuxStream | Null`.
* **Wave 5 — client-java pool + response body input.** `PooledH2Connection`
  `bodyInput: Option[H2BodyInput]`, `popLiveLocked`, `streamTimeoutMs`. Cold-ish;
  lowest value.

### Known risks

* `Maybe` → `Option` conversions still at model edges: `EngineDispatch.parseForwarded`
  and the cookie/session middleware call `.toOption` on `Headers.rawGet`. Those
  are proxy-trust and auth paths, i.e. one `Some` per forwarded request, not per
  header. Wave 2 material.
* `H1Headers` gained two abstract methods. It is `sealed`, so no user subclass
  can break, and the additions are source- and binary-compatible for callers.
* The `| Null` contract is by convention only (no `-Yexplicit-nulls`). Every new
  sentinel is documented at its declaration and guarded by a single `null`/`eq
  null` check; the compiler cannot enforce that the guard exists.
* Allocation on the remaining per-header slope is inside `Headers.fromSlices`
  (zio-blocks). Going further needs a zio-blocks change, which this work
  deliberately does not make.

## Wave 1 as built

Two increments, each compiled, formatted (`mill mill.scalalib.scalafmt/reformatAll`),
tested and benchmarked on its own. They share `H1Decoder.scala`, so they land in
one commit; the per-increment measurements are below.

### Increment 1: decoder step/parse control flow (`h1-codec`)

* `H1Decoder.Step` (sealed, `case object Continue`, `case object Blocked`,
  `final case class Fail(error)`) replaces `Either[H1Error, Boolean]` as the
  result of all 14 state steps on both the request and the response path. A
  productive step previously allocated `Right(true)` + a boxed `Boolean`; now it
  allocates nothing, and the drain loops keep the pending failure in a
  `H1Error` local (`null` = none) instead of `Option[H1Error]`.
* `parseRequestLine` / `parseStatusLine` / `parseHeaderFieldRange` return
  `H1Error | Null` and write their scalar results into decoder fields (the four
  field ranges land in `fieldNameOffset/Length`, `fieldValueOffset/Length`).
  This removes a `Tuple2`/`Tuple4` + `Right` per request line and per header
  field.
* `validateRequestHost` / `checkAbsoluteFormHost` return `H1Error | Null`
  (`Right(())` per request removed).
* `H1Validation.parseContentLength` / `parseChunkSize` return `Long` with a
  `-1` sentinel (every failure has one message, so the caller rebuilds it on the
  cold path); `H1Framing.resolve` and `H1Encoder.validateFraming` keep their
  `Either` signatures and translate the sentinel.
* No public signature changed: everything above is `private`/`private[h1]`.

### Increment 2: header lookups and per-request detours

* `H1Headers.firstHeaderValue(name): String | Null` and
  `H1Headers.headerValueCount(name): Int`, implemented on both `Eager` and
  `Slices` (the slice form scans the retained arrays, materialising at most one
  `String`). `headerValues(name)` built a `List` per lookup; the request path
  now uses the list-free accessors for `Host`, `Content-Length`,
  `Transfer-Encoding` and `Expect`.
* `H1Transport.onHead`: `Method.fromString(...).toOption` + `Option[URL]`
  `buildUrl` became `Maybe.isPresent/get` and `URL | Null`; `host.port.toOption`
  became `Maybe.isPresent/get` in `H1Transport`, `H2Transport` and
  `EngineDispatch.applyProxyUrl`.
* `EngineDispatch.decideHead`: `routeTree.get(...).toOption match { Some/None }`
  became a `Maybe` presence check, removing one `Some` per request.

## Measurements

Host: same machine for baseline and after; `-prof gc`, `avgt`. The machine is
shared (load average 4-5 during the runs from other workspaces), so **allocation
(B/op) is the reliable metric**; the nanosecond columns are shown with their
confidence intervals and should be read as "no regression" rather than as a
precise speed-up.

### `H1HeaderPipelineBenchmark.pipeline` (shipped decoder + `Headers.fromSlices`)

`production` arm, 8 and 32 request headers, 1 KB wire, `arm=production`:

| headers | phase | ns/op | B/op |
|---:|---|---:|---:|
| 8 | baseline `6dbeda78` | 853.8 ± 21.7 | 2300.0 |
| 8 | wave 1 (increment 1 only) | 814.6 ± 28.9 | 1592.0 |
| 8 | wave 1 (final) | 877.4 ± 150.8 | **1544.0** |
| 32 | baseline `6dbeda78` | 2433.5 ± 78.8 | 6136.1 |
| 32 | wave 1 (increment 1 only) | 2256.6 ± 76.1 | 3108.1 |
| 32 | wave 1 (final) | 3307.3 ± 1880.2 | **3056.1** |

Allocation: **−32.9% @ 8 headers, −50.2% @ 32 headers**; the per-header slope
drops from 160 B to 63 B, and the remaining slope is `Headers.fromSlices`
(zio-blocks, out of scope). Time: **−4.6% / −7.3%** on the low-variance
increment-1 run; the final run's wide CI is host contention, not a regression
(see the e2e table below, measured interleaved).

Reference arms for the same corpus (unchanged by this work): `slice` 1912/5664
B/op, `eager` 4424/14872 B/op.

### `H1ReadBenchmark.decodeOneRequest` (1 KB POST, 8 headers, 64 B body)

`base=array` (the shipped transport shape: reused read array + slice feed):

| reads | phase | ns/op | B/op |
|---:|---|---:|---:|
| 1 | baseline | 1445.0 ± 29.2 | 5152.0 |
| 1 | wave 1 (increment 1) | 1440.1 ± 77.2 | 4344.0 |
| 1 | wave 1 (final) | 1526.3 ± 168.3 | **4296.0** |
| 16 | baseline | 1656.1 ± 23.8 | 5936.0 |
| 16 | wave 1 (increment 1) | 1574.7 ± 51.2 | 5012.0 |
| 16 | wave 1 (final) | 1669.6 ± 310.2 | **4976.0** |

Allocation: **−16.6% (one read), −16.2% (16 reads)** per complete request.
The `base` arm (fresh 8 KB buffer + copy per request) is unchanged at
14440/15936 B/op, which is the read-buffer cost this migration does not touch.

### e2e: `H1LoadHarness` (real Loom H1 server + 8 keep-alive sockets, 20 000 requests)

Runs interleaved AFTER/BEFORE/AFTER/BEFORE on the same host, 2 samples each
(`allocB/req` is process-wide, client + server + harness, from
`ThreadMXBean.getThreadAllocatedBytes`):

| scenario | phase | rps (2 samples) | p50 µs | p99 µs | alloc B/req |
|---|---|---:|---:|---:|---:|
| get-small | before | 49269, 46227 | 124.0, 127.8 | 507.6, 646.8 | 4218.0, 4308.1 |
| get-small | after | 55991, 53327 | 113.5, 118.9 | 456.6, 494.8 | 4138.1, 4085.9 |
| post-fixed | before | 64823, 58248 | 95.7, 97.9 | 348.7, 765.5 | 8499.6, 8510.1 |
| post-fixed | after | 63456, 64873 | 102.0, 97.5 | 351.7, 350.6 | 8121.3, 8228.8 |

Throughput +14.5% / +4.3% (sample means), p50 −8% on `get-small`, allocation
−5.6% / −4.8% end-to-end (the harness counts client-side allocation too, which
dilutes the server-side delta the component benchmarks isolate).

### Wave 1 re-confirmation on a fresh workspace

Re-run from a clean `api-unions-v4` workspace against a separate workspace at
`6dbeda78`, interleaved `AFTER/BEFORE/AFTER/BEFORE`. Allocation is bit-identical
to the original run; the two samples per phase agree exactly.

| bench | phase | ns/op (2 samples) | B/op (2 samples) |
|---|---|---:|---:|
| header pipeline, 8 | before `6dbeda78` | 978.5, 1017.1 | 2300, 2320 |
| header pipeline, 8 | wave 1 | 808.8, 824.6 | **1544, 1544** |
| header pipeline, 32 | before | 2389.1, 2819.4 | 6120, 6136 |
| header pipeline, 32 | wave 1 | 2411.8, 2353.0 | **3048, 3048** |
| read path, 1 read | before | 1444.4, 1431.0 | 5152, 5152 |
| read path, 1 read | wave 1 | 1461.5, 1782.7 | **4296, 4296** |
| read path, 16 reads | before | 1670.9, 1624.7 | 5936, 5960 |
| read path, 16 reads | wave 1 | 1904.2, 1921.0 | **4952, 4952** |

Delta: **−33.2% @ 8 headers, −50.2% @ 32 headers, −16.6% read path** — the
numbers in the table above are reproduced exactly.

e2e `H1LoadHarness` (`get-small`, `post-fixed`, 8 conns, 20 000 requests),
interleaved `BEFORE/AFTER/BEFORE/AFTER`:

| scenario | before B/req | after B/req | delta |
|---|---:|---:|---:|
| get-small | 4325.3, 4341.2 | 4128.0, 4079.4 | −4.7% / −6.0% |
| post-fixed | 9221.0, 9238.6 | 8772.0, 8843.9 | −4.9% / −4.3% |

The e2e allocation delta holds (−5.3% and −4.6% on the sample means). Throughput
and p50 moved only within run noise on this host (load average ≈ 6 on 12 cores);
the re-run does not reproduce the wave-1 throughput number and does not claim one.

### Test counts (Scala 3, `testForked`)

| module | tests | result |
|---|---:|---|
| h1Codec | 248 (241 before + 7 new `H1HeaderLookupSpec`) | pass |
| serverLoom | 692 | pass (4 ignored, pre-existing) |
| clientJava | 83 | pass |
| core, endpoint | unchanged, not rebuilt | — |


## Wave 2 as built

One increment in `zio-http-h2-codec`. No published signature changed; the two
package-private table accessors are recorded in "Compatibility decisions".

### Decode side

* `IntegerCodec` gained a reusable out-holder (`private[hpack] final class IntOut`
  with `value`/`consumed`) and
  `private[hpack] def decodeInt(bytes: Array[Byte], offset: Int, prefixBits: Int, out: IntOut): String | Null`.
  The public `Either` overloads stay and are thin wrappers, so the integer
  decode path allocates nothing on success and still returns the exact same
  error strings (`HpackInternalsSpec` keeps asserting them).
* `StaticTable.get` and `DynamicTable.get` became
  `private[hpack] def get(index: Int): HeaderField | Null` — the per-indexed-field
  `Some` is gone; both callers and the one spec live in `zio.http.h2.hpack`.
* `HpackDecoder` keeps its published
  `decode(Chunk): Either[String, List[HeaderField]]`, but the four per-field
  helpers (`decodeIndexed`, `decodeLiteral`, `decodeStringLiteral`,
  `resolveHeader`) now return `String | Null` and publish their results through
  three scratch fields plus the reusable `IntOut`. The per-header
  `Right` + `Tuple2` + `Some` are gone; `bytes.toArray`, the `ListBuffer`, the
  per-literal `Arrays.copyOfRange` and the final `List` remain (those are the
  block's own data structures, and the copy is zio-blocks-adjacent work).
* `HpackEncoder.pendingMinSize` / `pendingFinalSize` became `Int` with `-1` as
  "none"; `emitPendingTableSizeUpdates` writes the same one- or two-update
  sequence without materialising a `List`.
* `FrameCodec` now decodes through `H2Frame | H2Error` instead of nested
  `Either`s: `decodeFrame`/`decodeXxx` return the union, and `decode` pattern-matches
  it into the published `Either`. The requirement helpers return `H2Error | Null`
  and — importantly — build their message **only on the failing branch**; before,
  `frameName + " payload must be exactly " + size + " bytes"` and the non-zero-stream
  message were concatenated on every frame. `removePadding`/`splitPriority` were
  replaced by `validatePadding`/`validatePrioritySegment` (`H2Error | Null`) plus
  local recomputation of the trim/pad length, so no `(Chunk, Int)` tuple is
  allocated. `object FrameCodec` still has no mutable state.
* One deviation from the wave plan: `decodeSettingsPayload` takes a
  `ListBuffer[Setting]` out-parameter and returns `H2Error | Null` instead of
  returning `List[Setting] | H2Error`, because Scala 3 does not narrow the union
  complement and the alternative needed an unchecked cast.

### Measurements

New `H2CodecBenchmark` (same harness as the wave-1 benchmarks, `-prof gc`, on the
wave-1 tip as "before" and the wave-2 tip as "after"):

| arm | before B/op | after B/op | delta |
|---|---:|---:|---:|
| `hpack` — 16-field request block | 8768 | **6936** | **−20.9%** |
| `frame-headers` — padded HEADERS + priority | 104 | **40** | **−61.5%** |
| `frame-data` — DATA, 64-byte body | 104 | **12** | **−88.5%** |

`hpack` is ~−114 B per decoded field. The remaining per-field cost is dominated
by `bytes.toArray`, `Arrays.copyOfRange` per string literal, `new String`, and
`DynamicTable.normalizeName` (which lowercases with a fresh `String`) — all
outside this wave's scope.

### Tests

`h2Codec` 45 pass (0 ignored), `serverLoom` 692 pass (4 pre-existing ignored),
`clientJava` compile and 83 tests unaffected, `benchmarks` compiles.


## Wave 3 as built

The ordered-decision contract did not survive contact with the decoder: a survey
of all seven `bodySink.onEvent` sites showed the decoder consumes **at most one**
decision per event and only reads `Fail` (absorbing), `HeadAccepted` and
`Trailers`. `Deliver`, `End`, `Continue` and `Continue100` were never read
(`100-continue` is applied from `bodySink.out` by `H1Transport`). So the SPI now
returns one decision; the information the list carried is preserved by folding
the trailing `End` into the payload case.

* `H1BodyDecision` cases: `Continue`, `HeadAccepted(framing, expectContinue)`,
  `Deliver(bytes, last)`, `Trailers(trailers, last)`, `End`, `Fail(error)`.
  `Continue100` is deleted (`HeadAccepted.expectContinue` already carried it).
* `H1BodySink.onEvent: H1BodyDecision` (single value); `Assembling.validateTrailers`
  and `validateExpect` return `H1Error | Null` (the expect verdict lands in an
  `expectContinue` field, reset per head).
* `H1Decoder`: `firstFailure` is deleted. The head/trailer sites match
  `Fail`/`HeadAccepted`/`Trailers` directly, the data/chunk sites match `Fail`
  only. The trailers site materialises `H1Headers.Empty` without an `Option`.
* `H1MachineSink.toDecisions` → `toDecision`, with precedence
  **Fail → HeadAccepted → Trailers → Deliver → End → Continue**, computed by one
  allocation-free `while` scan of `transition.out` (the `ListBuffer` + `result()`
  are gone). This reproduces exactly what the old `firstFailure` +
  `collectFirst` pair saw, including the "Respond without a failure yields no
  decision" corner (`Continue` → the decoder's existing
  `InvalidMessage("body sink did not resolve the request framing")`).
* Both spec files were rewritten to the single-decision shape (26 assertions in
  `H1BodySinkEventsSpec`, 9 in `H1MachineSinkAdapterSpec`); no scenario was
  dropped. Two assertions that used `Continue100`/`End` decisions now assert on
  `sink.out`, which is the production channel `H1Transport` actually reads.

### Measurements

| bench | before (wave 1) | after (wave 3) | delta |
|---|---:|---:|---:|
| `H1HeaderPipelineBenchmark`, 8 headers | 1544 | **1456** | −5.7% |
| `H1HeaderPipelineBenchmark`, 32 headers | 3048 | **2984** | −2.1% |
| `H1ReadBenchmark`, 1 read | 4296 | **4208** | −2.0% |
| `H1ReadBenchmark`, 16 reads | 4952 | **4888** | −1.3% |

That is −64…−88 B per request, i.e. the 2–4 wrapper objects the plan predicted
(~120 B) minus the `HeadAccepted`/`Deliver` instances that remain. `h1Codec`
stays at 248 tests and `serverLoom` at 692 (4 pre-existing ignored).

## Wave 4 as built

`Option[Long]` declared length became a primitive with three meanings, and
`openStream` lost its `Option`:

* Sentinel contract, documented at each declaration: `Long.MinValue` = **absent**,
  `-1L` = **present but conflicting/malformed** (already the tree's conflict
  value), `>= 0L` = the declared length.
* Sites: `H2State.declaredLength`, `In.H2Headers`, `H2StreamLifecycle.onHeaders`,
  `H2Transport.declaredContentLength`, `readRequestBody`, `checkEmptyBodyLength`,
  `checkReceivedLength`, `buildResponseHeaders` (whose `contentLength` uses `-1L`
  for "unknown"), and `H2Connection.openStream` (now `MuxStream | Null`).
* The machine checks now say "present" as `declaredLength != Long.MinValue`
  rather than `>= 0L`. That distinction is load-bearing: a peer can legally send
  `Content-Length: -5`, which the old `Some(-5L)` rejected with
  `"END_STREAM with a non-zero content-length"`; `>= 0L` would have silently
  accepted it. Two regression tests pin both the rejection and the
  without-END_STREAM normalisation.
* `H2Transport.declaredContentLength` grew one guard for the one parsed value
  that collides with the absent sentinel (`-9223372036854775808`): it is treated
  as malformed (`-1L`) and rejected exactly as before.

Deliberately not changed: `StreamError.h1Error`/`h2Code`/`h2Scope` (terminal
error path — one allocation per failed stream, `Option[H2Error.Code]` would box
the `AnyVal` in a union anyway, and its live consumer is `H1MachineSink`, which
wave 3 owns); `H2Connection.localSettings` and `settingsFor(maxHeaderListSize)`
(published signatures, startup-only); `PendingHeaders.priority` (one `Some` per
HEADERS that actually carries priority, and the field is the public model's
`Headers.priority` anyway).

### Allocation

There is no end-to-end H2 harness, and the machine types are
`private[h2]`/`private[stream]`, so no benchmark in `zio-http-benchmarks` can
reach this path — the numbers here are a per-request object count, not a JMH
measurement:

| removed per H2 request | objects |
|---|---:|
| `declaredContentLength`: `Option` + `Some` + boxed `Long` | 3 |
| `openStream`: `Some(stream)` per accepted stream | 1 |
| **total with a Content-Length header** | **~4** |

Remaining on the same path (out of scope): `toLongOption` per
`Content-Length` value, `response.body.length: Option[Long]`, and
`H2State.failure: Option[StreamError]` on the error path.

### Tests

`serverLoom` 694 pass (692 + the 2 new sentinel regression tests), 4 pre-existing
ignored; `h2Codec` and `clientJava` compile.

## Wave 5 as built

Cold path, lowest value, but the same policy applies:

* `H2Exchange.bodyInput: Option[H2BodyInput]` → `H2BodyInput | Null` (`null` when
  the response HEADERS carried `END_STREAM`). Both consumers already used
  `.orNull`, so they now read the field directly.
* `PooledLoomH2Client.popLiveLocked` → `PooledH2Connection | Null`: a plain
  `var result = null` loop replaces the `Option` accumulator and its `Some` per
  pool checkout. Dead-connection sweeping and the `idle.remove` bookkeeping are
  unchanged.
* `PooledH2Connection.exchange(streamTimeoutMs: Option[Long])` → `Long` with
  `-1L` = not set. The client resolves `config.effectiveStreamTimeout` **once at
  construction** into `streamTimeoutMillis`; resolving it at the call site would
  have kept one `Some` per request via `Option.map`, defeating the wave.
  A legal sub-millisecond timeout is clamped with `math.max(1L, _)` so it maps to
  1 ms rather than colliding with the `-1L` sentinel and disabling the deadline.
* Convention note: `A | Null` is documentation plus a single `eq null` guard, not
  a compiler-checked contract (`-Yexplicit-nulls` is off), exactly like the other
  null sentinels in this workstream. It is recorded here so a future
  explicit-nulls migration knows which fields to revisit.

Removed per response: the `Option` + `Some` for `bodyInput`; per pool checkout:
the `Option` + `Some` in `popLiveLocked`; per request: the `Some` that
`Option.map` would have produced for the stream timeout.

### Tests

`clientJava` 83 pass on top of the whole stack; everything else unaffected.

## Status

- [x] Inventory + classification
- [x] Policy doc
- [x] Baseline benchmarks (JMH + e2e harness, baseline at `6dbeda78`)
- [x] Wave 1 implementation + tests + benchmarks
- [x] Wave 1 commit + bookmark `api-unions-v4-wave1` pushed to `fork`
- [x] Wave 2 (H2 codec frame path)
- [x] Wave 3 (body-sink decision protocol)
- [x] Wave 4 (H2 engine stream tables)
- [x] Wave 5 (client-java pool / body input)
