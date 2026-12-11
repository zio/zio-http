# H2 streaming request bodies: allocation and heap evidence

Harness: `zio-http-benchmarks/src/main/scala-3/zio/http/benchmarks/e2e/H2StreamingBodyHarness.scala`.
Design: `docs/plans/h2-streaming-request-bodies-design.md`.
Base: `v4.x` `6dbeda78` + the `stream-body-*` stack.

## Method

- One real `LoomServer` (`Protocol.H2C`, loopback, ephemeral port) serves two
  routes: `POST /buffered` (default `Route`; the handler calls `body.toChunk`)
  and `POST /stream` (`Route#streamBody`; the handler counts bytes through
  `body.toStream.runForeach`).
- A raw HTTP/2 client uploads a 10 MiB body in 16 KiB DATA frames and honours
  both flow-control windows; it never buffers the body.
- For the measured upload, DATA frames are encoded **before** the measurement
  window, so the client's wire bytes are not attributed to the engine.
- `allocated/req` = `com.sun.management.ThreadMXBean.getTotalThreadAllocatedBytes`
  delta for **all live JVM threads** across the upload.
- `peak heap/req` = max of `Runtime.totalMemory - freeMemory` above the
  post-`System.gc()` baseline, sampled every 200 us.
- 3 warmup uploads, 20 measured uploads, sequential, one connection.

Commands (JDK 25, one machine, client and server share the JVM):

```bash
JAVA_TOOL_OPTIONS="-Xmx1g" ./mill 'benchmarks.jvm[3.9.0].runMain' \
  zio.http.benchmarks.e2e.H2StreamingBodyHarness --bytes 10485760 --iterations 20 --warmup 3
```

## Results: 10 MiB body, 640 DATA frames, `-Xmx1g`

| route | p50 | p99 | allocated/req | peak heap/req | max peak heap |
|---|---|---|---|---|---|
| `/buffered` | 500.22 ms | 17709.53 ms | 3245.00 MB | 234.06 MB | 282.97 MB |
| `/stream` | 222.07 ms | 252.60 ms | 40.41 MB | 41.02 MB | 42.50 MB |

The same run at `-Xmx512m` produced `/buffered` 393.90 ms p50, 17627.21 ms p99,
3244.33 MB allocated, 133.07 MB median peak; `/stream` 223.74 ms p50, 239.37 ms
p99, 40.40 MB allocated, 40.96 MB median peak. The numbers are stable for
allocation and for the streamed route; only the buffered peak tracks the heap
headroom.

The 17.7 s buffered p99 is a real full-GC outlier, not a measurement glitch: the
buffered path allocates ~3.2 GB to accept 10 MiB. `H2Transport.readRequestBody`
accumulates through `Chunk.newBuilder`, whose repeated append copies the
accumulated prefix, so a 640-frame body costs O(frames²) bytes. The streamed
route is frame-granular and stays linear.

`/stream`'s 40 MB allocation and 41 MB sampled peak are dominated by the
transient per-byte `Stream` adapter and by the client's frame decode, not by
retention: the next section proves the body itself is never held.

## Hard bound: body larger than the heap

If the body were materialised anywhere, a 128 MiB upload could not complete in a
64 MiB heap. The streamed route does:

```bash
JAVA_TOOL_OPTIONS="-Xmx64m" ./mill 'benchmarks.jvm[3.9.0].runMain' \
  zio.http.benchmarks.e2e.H2StreamingBodyHarness --mode bound --bytes 134217728
```

```
mode=bound body=134217728 frame=16384
maxHeap=64MB
bound completed: uploaded=134217728 bytes, response=134217728,
  latency=1948.89 ms, maxObservedHeapDelta=9.48 MB, maxHeap=64 MB
```

This is the production bound: receive memory is the 64 KiB stream window plus at
most one frame, not the body size. The buffered route cannot pass this test by
construction.

## What the numbers do and do not show

- They show the streamed route does not retain or copy the body: allocation is
  frame-granular and a body twice the heap streams successfully.
- They do not show the streamed route is always faster. It is faster here
  because avoiding the O(frames²) builder copies dominates the per-byte
  adapter cost; on a one-frame body the difference would be much smaller.
- Client and server share one JVM and one CPU; latency includes the client's
  raw frame handling. Absolute numbers are not a throughput claim.
- p99 over 20 samples is the maximum sample; see the GC note above.

## Reproduce / inspect

- Harness source: `zio-http-benchmarks/.../e2e/H2StreamingBodyHarness.scala`
  (`--mode measure|bound`, `--bytes`, `--frame`, `--iterations`, `--warmup`).
- Functional tests: `serverLoom` `H2StreamingRequestBodySpec`,
  `FlowControllerStreamingCreditSpec`; frozen suites unchanged.
