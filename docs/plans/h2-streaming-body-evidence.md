# Streaming request bodies: allocation and heap evidence

Harness:
`zio-http-benchmarks/src/main/scala-3/zio/http/benchmarks/e2e/H2StreamingBodyHarness.scala`.
Base: `v4.x` plus the `stream-body-*` stack (request bodies stream by default;
no route-level body mode).

## Method

- One real `LoomServer` (`Protocol.H2C`, loopback, ephemeral port) serves two
  routes: `POST /buffered` (the handler calls `body.toChunk`, eagerly aggregating
  the whole body) and `POST /stream` (the handler counts bytes through
  `body.toStream.runForeach`). Both routes use the same default streaming
  transport; the client declares the full 10 MiB length, which is above
  `Connector.prefetchThresholdBytes` (64 KiB), so neither body is prefetched.
- A raw HTTP/2 client uploads the 10 MiB body in 16 KiB DATA frames and honours
  both flow-control windows; it never buffers the body.
- In `--mode measure`, the client pre-encodes the 10 MiB body into DATA frames
  before the measurement window, so its wire bytes are excluded from the
  engine's delta; in `--mode bound` it generates frames from one reusable chunk
  so neither side holds the body.
- `allocated/req` =
  `com.sun.management.ThreadMXBean.getTotalThreadAllocatedBytes` delta for
  **all live JVM threads** across the upload.
- `peak heap/req` = max of `Runtime.totalMemory - freeMemory` above the
  post-`System.gc()` baseline, sampled every 200 us. No GC is forced during the
  ~200 ms upload, so this is an allocation-pressure peak delta in the shared
  client+server JVM, not a live-heap working-set proof; the bound-mode run below
  is the bounded-memory evidence.
- 3 warmup uploads and 20 measured uploads **per route**, one connection,
  `/buffered` measured before `/stream` on the same warmed JVM.

Commands (JDK 25, one machine, client and server share the JVM):

```bash
JAVA_TOOL_OPTIONS="-Xmx1g" ./mill 'benchmarks.jvm[3.9.0].runMain' \
  zio.http.benchmarks.e2e.H2StreamingBodyHarness --bytes 10485760 --iterations 20 --warmup 3
```

## Results: 10 MiB body, 640 DATA frames, `-Xmx1g`

| handler | p50 (ms) | p99 (ms) | allocated/req | peak heap/req | max peak heap |
|---|---|---|---|---|---|
| `/buffered` (`body.toChunk`) | 114.28 | 156.31 | 49.65 MB | 50.63 MB | 53.02 MB |
| `/stream` (`body.toStream.runForeach`) | 262.13 | 339.62 | 40.24 MB | 40.74 MB | 41.55 MB |

Both routes stream the request from the wire in 16 KiB frames; the transport
does not accumulate the body. `/buffered` then asks the handler-visible `Body`
for eager aggregation, which reads all chunks into one materialized `Chunk`
(zero-copy only for a single chunk; for 640 frames one destination array and a
bulk `copyToArray` per chunk), so it pays ~10 MiB of body-proportional
allocation. The chunk becomes garbage once the handler returns the length
response (the no-GC sampler still sees it). `/stream` reads incrementally on
the unboxed `Byte` lane and never materializes the body. The ~40 MB shared
allocation-pressure baseline is dominated by the client's frame handling and
the raw socket/JVM workload, so the difference between the two rows (~10 MB
allocation and ~10 MB peak delta) tracks the body size as expected.

The eager collection is bulk/chunk-based (`RequestBodyChunkStream.collectChunks`)
rather than folding byte-by-byte: a 640-frame 10 MiB `toChunk` costs ~10 MB of
body-sized allocation and stays body-proportional rather than frame-bounded.

## Hard bound: body larger than the heap

If the body were materialized anywhere, a 128 MiB upload could not complete in a
64 MiB heap. The incrementally consumed route does:

```bash
JAVA_TOOL_OPTIONS="-Xmx64m" ./mill 'benchmarks.jvm[3.9.0].runMain' \
  zio.http.benchmarks.e2e.H2StreamingBodyHarness --mode bound --bytes 134217728
```

```
mode=bound body=134217728 frame=16384
maxHeap=64MB
bound completed: uploaded=134217728 bytes, response=134217728,
  latency=1811.66 ms, maxObservedHeapDelta=9.49 MB, maxHeap=64 MB
```

This is the production bound: receive memory is the 64 KiB stream window plus at
most one frame, not the body size. An eager `toChunk` handler cannot pass this
bound by construction; only engine prefetching of a small declared body or an
explicit handler materialization can hold a body, and here the declared length
is far above the 64 KiB threshold and the bound handler never materializes.

## What the numbers do and do not show

- They show the streaming transport is frame-granular and the handler's choice
  to materialize is what makes memory grow with body size; a 128 MiB body
  streams through a 64 MiB heap when consumed incrementally.
- They do not claim streaming is always faster. In this run `/buffered` p50 is
  lower because bulk `toChunk` avoids per-byte handler work in `runForeach`; the
  streamed route's advantage here is bounded memory and allocation, not latency.
- Client and server share one JVM and one CPU; latency includes the client's raw
  frame handling. Absolute numbers are not a throughput claim.
- p99 over 20 samples is the maximum sample.

## Reproduce / inspect

- Harness source: `zio-http-benchmarks/.../e2e/H2StreamingBodyHarness.scala`
  (`--mode measure|bound`, `--bytes`, `--frame`, `--iterations`, `--warmup`).
- Functional tests: `serverLoom` `H1StreamingRequestBodySpec`,
  `H2StreamingRequestBodySpec`, `FlowControllerStreamingCreditSpec`.
