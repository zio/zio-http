# H1 demand gating

> Status: resolved. `H1StreamMachine.demand` is the read-size contract on the H1
> wire: the transport sizes each socket read from it and the decoder caps each
> streaming slice by it, bounded by the read buffer, retention room and the
> route's remaining body allowance. Pinned by `H1DemandGatingSpec`.

## Scope (original)

Make `H1StreamMachine.demand` the actual read-size contract on the H1 wire.
Before this change the machine reported `demand` but `H1Transport` read
whatever the adaptive buffer held and `H1Decoder` sliced whatever was buffered,
so a body the machine wanted in small pieces could still be read ahead at full
buffer size and a route limit could not bound how much the socket read.

## Final behavior (as built)

- **SPI:** `H1BodySink.demand: Int` (default `Int.MaxValue` for the strict
  `Assembling` sink, so codec-only callers keep their historical slices);
  `H1MachineSink` returns `H1StreamMachine.demand(state)` and
  `H1Decoder.bodyDemand` exposes it to the streaming cursor.
- **Socket reads:** `H1Transport.readLength` computes
  `min(read buffer capacity, retention room, demand)` while a body is active
  (`max(1, ...)` so framing progress can still be made); when demand is `0`
  (head, trailers, next pipelined request) the buffer and retention bounds
  alone apply, so headers still read at full buffer size. Streaming reads also
  take the route's remaining body allowance as a cap, so a route-level limit
  bounds both the streaming slice and the wire read.
- **Streaming slices:** `H1Decoder` caps a streamed fixed slice / chunk-data
  slice to `bodySink.demand` before the route-limit check; `H1RequestBody`
  passes `min(remaining route allowance, demand)` as the `pullBody` budget.
  A crossing byte still fails with `RequestBodyException.TooLarge` (413) as
  before; the crossing read is now bounded by the remaining allowance plus one
  detection byte instead of a full buffer.
- **Preserved semantics:** header-first routing, stream-default bodies,
  `prefetchThresholdBytes` (a fixed body no larger than threshold still reads
  eagerly to completion before dispatch, with demand-sized reads), one-shot
  `Request.body`, chunked framing/trailers, `Expect: 100-continue`, pipelining,
  `BodyPolicy.Buffer`/`Discard` framing consumption, smuggling/limit/linearity
  invariants, and the opt-in `fsm_trace` ring are unchanged.
- **Read buffer:** starts at 1 KiB and grows to 64 KiB, as before; demand now
  caps each read within those bounds instead of the buffer alone choosing the
  length.

## Evidence

`H1DemandGatingSpec` drives the real `H1Transport` over a scripted socket
stream that records every `InputStream.read(_, _, len)` request length:

| case | trace of requested read lengths (bytes) |
|---|---|
| 100,000 B streamed fixed body, consumer pulls one chunk at a time | header 1024, then body 1024, 2048, 4096, 8192, 16384, 32768, **35488** (tail equals the remaining demand, not the 65536 buffer) |
| 200,000 B chunked chunk (size line then data) | header 1024, line 1024, then 1024, 2048, 4096, 8192, 16384, 32768, 65536, 65536, **4416** (chunk tail demand), trailing framing 65536 |
| chunked body, route `bodyLimit(8)` | header 1024, then **8, 5, 1** (the crossing byte); the old buffer-sized read would have requested 1024 and returned 1024 bytes |
| prefetched 12 B declared body | header 1024, then **12**; handler starts only after 2 reads and sees the full prefetched body |
| fixed `Content-Length: 5` streamed body + pipelined `GET /ok` | 1024, **5**, 1024; the body tail read asks only for the 5 demand bytes, leaving the next request in the stream |

The paused-consumer trace asserts no read occurs while the single-chunk
consumer is parked (reads stay at header + first 1 KiB body read), then resumes
to the full 100,000 B. The live-wire slow-consumer case writes a 16 MiB body:
the client writer is still blocked 400 ms after the handler pauses on the first
byte, then completes after release with the exact byte count, a 200 response,
and a usable keep-alive connection (no RST). Prefetch and pipelined
fixed/chunked bodies also pass over real loopback sockets.

## Gates

- `./mill mill.scalalib.scalafmt/checkFormatAll` — clean
- `./mill 'serverLoom.jvm[3.9.0].test.testForked'` — **787 passed**, 0 failed, 4 ignored
  (includes the new 8-test `H1DemandGatingSpec`; frozen smuggling/linearity/
  keep-alive/limits/transport/head-first/headless/streaming-body suites unedited)
- `./mill 'h1Codec.jvm[3.9.0].test.testForked'` — **248 passed**, 0 failed
- `./mill 'benchmarks.jvm[3.9.0].test.testForked'` — **5 passed**, 0 failed
