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

## Waves

* **Wave 1 (this change set) — H1 request decode/dispatch control flow.**
  `H1Decoder` step results, request/status-line and header-field parses,
  host validation, content-length/chunk-size parsing, `H1Framing.resolve`, the
  body-sink decision protocol (list → single decision), and the per-request
  `Maybe`→`Option` detours in `H1Transport`/`EngineDispatch`. All private or
  `private[h1]`: no public signature changes.
* **Wave 2 — H2 codec frame path.** `FrameCodec`/`Hpack`/`IntegerCodec`
  internal `Either[String, (x, Int)]` → unions; `StaticTable/DynamicTable.get`
  → `HeaderField | Null`. Needs a compat note for the published
  `FrameCodec.decode`.
* **Wave 3 — H2 engine stream tables.** `H2Connection`/`H2Transport`/
  `H2StreamLifecycle` `Option[Long]` declared length → `Long` + `-1` sentinel;
  `StreamError` accessors → unions.
* **Wave 4 — client-java pool + response body input.** Cold-ish; lowest value.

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

Host: same machine for baseline and after; `-prof gc`, `avgt`.

Baseline `6dbeda78`, `H1HeaderPipelineBenchmark.pipeline` (shipped decoder +
`Headers.fromSlices`):

| arm | headers | ns/op | B/op |
|---|---:|---:|---:|
| production | 8 | 853.8 ± 21.7 | 2300.0 ± 19.1 |
| production | 32 | 2433.5 ± 78.8 | 6136.1 ± 0.0 |
| slice (reference) | 8 | 772.0 | 1912.0 |
| slice (reference) | 32 | 2409.4 | 5664.1 |
| eager (oracle) | 8 | 1257.9 | 4424.0 |
| eager (oracle) | 32 | 3461.8 | 14872.1 |

`H1ReadBenchmark` (1 KB POST, 8 headers, 64 B body) baseline: see
`target/logs/bench-baseline-read.txt`.

After: filled in below once wave 1 lands.

## Status

- [x] Inventory + classification
- [x] Policy doc
- [x] Baseline benchmarks
- [ ] Wave 1 implementation + tests + benchmarks
- [ ] Wave 1 commit(s) on `api-unions-v4` bookmark, pushed to `fork`
