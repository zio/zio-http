# Streaming-default soak, load, and streaming-body evidence

Fresh evidence run on **2026-12-21** on the merged `stream-default` stack at
base `v4.x` `dafd5c5d1106` (`perf(server): make h2 prefetch readAll accumulation linear (#4572)`),
in workspace `stream-soak` (`wpwwwzyv`). No production code was changed.

## Environment and method

- Linux container, loopback TCP only (`127.0.0.1`, ephemeral ports), cleartext
  `h2c` / `h1c`, no TLS, no proxy, no artificial latency.
- JDK 25 (Temurin `25.0.4.1+1`), Scala `3.9.0`, Mill `1.1.7`.
- 12 cores (AMD Ryzen 7 PRO 8700GE), 47 GiB RAM.
- All cells and harnesses run in a single JVM sharing CPU between client and
  server; absolute throughput/latency numbers are loopback observations, not
  deployment benchmarks.

Commands:

```bash
# Gated H2 flow-control / load cells
H2_LOAD_FULL=1 ./mill 'serverLoom.jvm[3.9.0].test.testOnly' \
  'zio.http.h2.H2FlowControlConformanceSpec' \
  'zio.http.h2.H2WindowUpdateLoadSpec' \
  'zio.http.h2.H2WindowUpdateFloodBoundSpec' \
  'zio.http.h2.H2ReceiveConcurrencySpec'

# Mixed H1/H2 soak with aborts + 2 GiB cumulative phase
H2_SOAK_MINUTES=5 ./mill 'serverLoom.jvm[3.9.0].test.testOnly' \
  'zio.http.h2.H2SoakMixedSpec'

# Streaming-body harness (10 MiB body, 16 KiB frames)
JAVA_TOOL_OPTIONS="-Xmx1g" ./mill 'benchmarks.jvm[3.9.0].runMain' \
  zio.http.benchmarks.e2e.H2StreamingBodyHarness --bytes 10485760 --iterations 20 --warmup 3

# Heap-bound streaming upload (128 MiB through a 64 MiB heap)
JAVA_TOOL_OPTIONS="-Xmx64m" ./mill 'benchmarks.jvm[3.9.0].runMain' \
  zio.http.benchmarks.e2e.H2StreamingBodyHarness --mode bound --bytes 134217728

# H1 loopback load harness smoke
./mill 'benchmarks.jvm[3.9.0].runMain' zio.http.benchmarks.e2e.H1LoadHarness \
  --scenario get-small --connections 32 --requests 20000
./mill 'benchmarks.jvm[3.9.0].runMain' zio.http.benchmarks.e2e.H1LoadHarness \
  --scenario post-fixed --connections 32 --requests 20000
```

## Result summary

| suite / harness | outcome |
|---|---|
| `H2_LOAD_FULL=1` flow-control/load suites | **14 passed, 0 failed** (3 m 43 s total) |
| `H2_SOAK_MINUTES=5` `H2SoakMixedSpec` | **1 passed, 0 failed** (8 m 54 s total; 537 s test) |
| `H2StreamingBodyHarness` measure `-Xmx1g` | completed (3 runs; see note on one exit anomaly) |
| `H2StreamingBodyHarness` bound `-Xmx64m` | completed 128 MiB upload, 9.17 MB peak delta |
| `H1LoadHarness` (`get-small`, `post-fixed`) | completed, 0 errors each |
| `h1Codec` module tests | **248 passed, 0 failed** (1 s 24 ms) |

## 1. Gated load cells (`H2_LOAD_FULL=1`)

### Advertised window / credit policy

| cell | measured |
|---|---|
| 1 MiB single stream | 65 DATA frames, 25 stream WUs (1 015 796 B), 26 connection WUs, 68 ms |
| 8 × 1 MiB concurrent, one connection | 590 DATA frames, per-stream WUs `29, 29, 27, 29, 27, 27, 25, 26`, per-stream WU bytes `1 048 570, 1 032 187, 1 048 551, 1 032 186, 1 032 173, 1 015 799, 999 324, 1 032 235`, 204 connection WUs, 2 691 ms |
| 4 × 256 KiB concurrent, one connection | 73 DATA frames, all four `200`, 0 resets, no GOAWAY, 461 ms |
| 2 GiB cumulative (2 048 × 1 MiB sequential) | 2 147 483 648 B, 137 497 DATA frames, 51 200 stream WU frames, 2 080 382 950 stream WU bytes, 460 800 WU wire bytes (0.021% of body), 0 failures / resets / GOAWAY, 216 913 ms (3 m 37 s) |
| 1-byte trickle, 256 KiB | 262 144 DATA frames, **7** stream WUs (229 376 B; `7 × 32768 = 229 376 ≤ 262 144`), 8 connection WUs, 1 128 ms; WU : DATA = 7 : 262 144 (≈ 1 : 37 449) |

Other conformance cells in the same run (all passed):

- 16 live streams at 65 532 B each cross the 1 MiB connection ceiling → server
  sends `GOAWAY(FLOW_CONTROL_ERROR)` (code 3), closes the connection, no reset
  frames, `connWindow = 0`.
- Reusing a completed stream id closes the connection without a second response,
  no GOAWAY/resets.
- Slow consumer parks at 49 152 B while a sibling 1 MiB upload returns `200`;
  after release the slow stream completes at 1 048 576 B, no resets/GOAWAY.
- `DATA` after `END_STREAM` returns the dropped credit: resets
  `(3, STREAM_CLOSED)` and `(1, STREAM_CLOSED)`, one connection WU of 32 768,
  window restored to 1 048 576, `dequeued = 32768`, `pending = 0`.

The 137 497 DATA frames for 2 GiB is slightly above `2048 × 64 = 131 072`
because the client emits an extra partial frame whenever its live window
alignment does not land on a 16 KiB boundary; it is flow-control batching
artefact, not retransmission or errors (same pattern as the earlier 133 226).

## 2. Mixed H1/H2 soak (`H2_SOAK_MINUTES=5`)

One H2 listener + one H1 listener; each round is 8 concurrent 1 MiB H2 uploads
on one connection plus continuous H1 GET/POST keep-alive load on two
connections, with an aborted H2 upload (`HEADERS` + `DATA`, `RST_STREAM(CANCEL)`,
stray `DATA`) every fifth round, followed by the 2 GiB sequential cumulative
phase on a new connection.

### Timeline (one sample per 10 rounds)

| t left | round | uploads | H2 GiB | DATA | WU | WU/DATA | round ms | H1 reqs | H1 errs | aborts | old-gen Δ MiB |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 297 | 0 | 8 | 0.008 | 588 | 416 | 0.707 | 1750 | 9 350 | 0 | 1 | 0.0 |
| 280 | 10 | 88 | 0.086 | 613 | 410 | 0.669 | 1667 | 145 105 | 0 | 3 | 2.5 |
| 262 | 20 | 168 | 0.164 | 628 | 417 | 0.664 | 2037 | 284 083 | 0 | 5 | 6.1 |
| 245 | 30 | 248 | 0.242 | 626 | 416 | 0.665 | 1850 | 417 928 | 0 | 7 | 6.5 |
| 227 | 40 | 328 | 0.320 | 608 | 416 | 0.684 | 1986 | 523 670 | 0 | 9 | 6.9 |
| 211 | 50 | 408 | 0.398 | 631 | 413 | 0.655 | 1403 | 624 347 | 0 | 11 | 7.2 |
| 194 | 60 | 488 | 0.477 | 632 | 415 | 0.657 | 1683 | 741 345 | 0 | 13 | 7.6 |
| 176 | 70 | 568 | 0.555 | 619 | 413 | 0.667 | 1620 | 874 079 | 0 | 15 | 8.1 |
| 158 | 80 | 648 | 0.633 | 635 | 414 | 0.652 | 1790 | 1 016 876 | 0 | 17 | 8.6 |
| 139 | 90 | 728 | 0.711 | 624 | 415 | 0.665 | 1793 | 1 166 877 | 0 | 19 | 9.0 |
| 122 | 100 | 808 | 0.789 | 637 | 418 | 0.656 | 2045 | 1 306 242 | 0 | 21 | 9.4 |
| 106 | 110 | 888 | 0.867 | 610 | 411 | 0.674 | 1802 | 1 434 338 | 0 | 23 | 9.8 |
| 89 | 120 | 968 | 0.945 | 630 | 418 | 0.663 | 1877 | 1 553 316 | 0 | 25 | 10.2 |
| 70 | 130 | 1 048 | 1.023 | 639 | 413 | 0.646 | 1630 | 1 675 497 | 0 | 27 | 10.6 |
| 52 | 140 | 1 128 | 1.102 | 598 | 415 | 0.694 | 1890 | 1 779 315 | 0 | 29 | 10.9 |
| 34 | 150 | 1 208 | 1.180 | 624 | 418 | 0.670 | 2112 | 1 882 243 | 0 | 31 | 11.3 |
| 17 | 160 | 1 288 | 1.258 | 627 | 415 | 0.662 | 1740 | 1 974 210 | 0 | 33 | 11.7 |
| 0 | 170 | 1 368 | 1.336 | 631 | 415 | 0.658 | 1611 | 2 070 661 | 0 | 35 | 12.1 |

Final line (172 rounds):

- 1 376 uploads, **1 442 840 576 B** (1.344 GiB) mixed H2 body
- 107 838 DATA frames, 71 175 WU frames, **WU/DATA range 0.612–0.709**
- **2 080 344 H1 requests, 0 H1 errors**
- 35 aborted uploads, **0 unexpected client-observed errors**
- old-gen delta **24 982 808 B (23.8 MiB)** at max, below the 256 MiB guard
- Cumulative phase: 2 147 483 648 B, 51 200 stream WU frames, 134 770 DATA
  frames, elapsed 233 596 ms (3 m 54 s), all streams exact-count `200`.

## 3. Streaming request-body harness

### 10 MiB body, `-Xmx1g` (primary run, 3 warmup + 20 measured per route)

| handler | p50 (ms) | p99 (ms) | allocated/req | peak heap/req | max peak heap |
|---|---:|---:|---:|---:|---:|
| `/buffered` (`body.toChunk`) | 478.92 | 522.54 | 50.31 MB | 51.64 MB | 52.55 MB |
| `/stream` (`body.toStream.runForeach`) | 266.09 | 273.34 | 40.29 MB | 40.83 MB | 41.50 MB |

Two further runs gave consistent allocation/peak rows and latency:

| run | `/buffered` p50 / p99 | `/stream` p50 / p99 | buffered alloc / peak | stream alloc / peak |
|---|---|---|---|---|
| 1 | 478.92 / 522.54 ms | 266.09 / 273.34 ms | 50.31 / 51.64 MB | 40.29 / 40.83 MB |
| 2 (note exit anomaly) | 479.14 / 513.13 ms | 267.10 / 276.54 ms | 50.34 / 51.99 MB | 40.27 / 40.73 MB |
| 3 | 479.96 / 487.88 ms | 260.87 / 283.71 ms | 50.29 / 51.67 MB | 40.29 / 40.64 MB |

The body-size delta still tracks the earlier harness report: `/buffered`
allocates ~10 MB more than `/stream` and tops out ~10 MB higher in sampled
peak heap, while both use the streaming transport. **Latency note:** `/stream`
p50 matches the earlier `262.13 ms` record, but `/buffered` p50 is ~479 ms here
versus `114.28 ms` in `h2-streaming-body-evidence.md`; this is reproducible
across three runs on this tree and is recorded as measured, without tuning or
masking. (Allocation/peak numbers are within ~1% of the earlier record.)

### Why `/buffered` p50 differs from the earlier record

A clean A/B was run on the same host/JDK/flags, fresh process each, alternating
order, two runs per side. (Note: `dafd5c5d` is the #4572 merge itself, so A is
its parent `377af60a06bb`; B is current `v4.x` `427fedb72d88`.)

| side | revision | run | `/buffered` p50 / p99 | `/stream` p50 / p99 | buffered alloc / peak | stream alloc / peak |
|---|---|---|---:|---:|---:|---:|
| A (pre-#4572) | `377af60a06bb` | A1 | 480.76 / 524.10 ms | 262.10 / 278.92 ms | 50.33 / 51.64 MB | 40.30 / 40.95 MB |
| A (pre-#4572) | `377af60a06bb` | A2 | 479.97 / 501.96 ms | 262.51 / 288.93 ms | 50.32 / 51.70 MB | 40.29 / 40.87 MB |
| B (current v4.x) | `427fedb72d88` | B1 | 479.77 / 520.68 ms | 259.73 / 277.20 ms | 50.32 / 51.66 MB | 40.29 / 40.83 MB |
| B (current v4.x) | `427fedb72d88` | B2 | 480.04 / 487.95 ms | 257.56 / 272.45 ms | 50.34 / 51.88 MB | 40.28 / 40.78 MB |

- **Not #4572.** The A/B difference on `/buffered` is noise (`479.97–480.76`
  vs `479.77–480.04 ms`; allocations/peaks match within sample noise). #4572
  only changes `H2RequestBody.readAll()` (prefetch accumulator). The 10 MiB
  harness declares `content-length: 10485760`, above
  `Connector.DefaultPrefetchThresholdBytes` (64 KiB), so
  `BodyDeliveryPolicy.shouldPrefetch` is false; `H2Transport` takes the
  streaming branch (`cursor = bodyReader(...)`, `BodyStream.streamed(() =>
  cursor.next(), ...)`) and never calls `readAll()`. The `/buffered` handler's
  `Body.toChunk` goes through `RequestBodyChunkStream.collectChunks()` pulling
  `H2RequestBody.next()` (the pull path); `readAll()`'s sole call site in the
  codebase is the prefetch branch in `H2Transport.scala:235`.
- **Not a harness or option change.** The harness blob
  (`0da9a7affd3aed20c6bfa38db584d2e6f11078dc`) is identical at PR #4558's head
  `3e5a2e6e`, its merge `5bf3150e`, `377af60a`, and `427fedb72`; the documented
  command and flags are unchanged (`--bytes 10485760 --iterations 20
  --warmup 3`, default `measure` mode, `-Xmx1g`). Production sources on PR
  #4558's branch base `bc43cac9` also match the merged pre-#4572 source for the
  body/H2 files (as do the harness blob and build file).
- **Earlier row is not reproducible on this host.** With identical harness,
  options, and pre-#4572 source, `/buffered` p50 is ~480 ms here rather than
  114.28 ms; `/stream` (~262 ms) and allocation/peaks match both records. Treat
  the earlier `/buffered` latency as an incomparable/unreproduced environment
  observation, not a regression from #4572. No production code change is
  warranted from this evidence; re-checking on the host that produced 114 ms
  would be needed to explain the original number.

### Hard bound: 128 MiB body through `-Xmx64m`

```text
mode=bound body=134217728 frame=16384
maxHeap=64MB
bound completed: uploaded=134217728 bytes, response=134217728,
  latency=1982.30 ms, maxObservedHeapDelta=9.17 MB, maxHeap=64 MB
```

An upload twice the heap size completes with receive memory bounded to the
streaming window plus a frame (~9.2 MB sampled peak delta), confirming the
merged engine does not materialize a body above the 64 KiB prefetch threshold.

## 4. H1 load harness smoke

| scenario | conns | requests | errors | rps | p50 µs | p99 µs | p999 µs | alloc B/req | gc ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `get-small` | 32 | 20 000 | 0 | 58 513 | 275.2 | 3 718.9 | 7 764.6 | 4 014.3 | 0 |
| `post-fixed` | 32 | 20 000 | 0 | 57 003 | 323.9 | 3 547.7 | 6 494.4 | 8 976.8 | 0 |

Both scenarios passed with 0 errors; the harness itself flags a heavy p999/p50
tail (28.2× / 20.1×), expected for a shared-JVM loopback smoke with no JIT
isolation.

## What this proves / caveats

- **Proves:** on the merged stream-default engine, all `H2_LOAD_FULL` cells
  pass (half-window credit amortization, per-stream isolation, 1 MiB connection
  ceiling, reset-drop true-up, 2 GiB cumulative with no window decay), the
  mixed H1/H2 soak passes with stable WU/DATA (0.612–0.709), zero H1 errors,
  zero unexpected errors, and bounded old-gen (23.8 MiB), and the streaming
  transport streams a 128 MiB body through a 64 MiB heap.
- **Caveats:** loopback/single-JVM shared CPU; raw window-honouring client, not
  `h2load`/`wrk`; WU counts are timing-dependent (wider batch splits give 7 vs
  4 stream WUs in the 1-byte trickle while staying inside the byte bound);
  old-gen is a single max-delta sample without forced GC; latency numbers are
  not a deployment claim.
- **Anomalies observed (not test failures):**
  1. On measure rerun 2, the harness printed the complete valid table and then
     the Mill `runMain` subprocess exited non-zero (`Subprocess failed`, no
     stack trace); immediate reruns 1 and 3 succeeded with the same numbers.
     Log: `/home/user/.oc2-data/tmp/opencode/stream-soak/h2-stream-measure-1g-rerun.txt`.
  2. `/buffered` p50 is ~479 ms on this tree vs 114.28 ms in the earlier
     harness doc; the A/B above shows this is not caused by #4572, a harness
     change, or option change, and the earlier latency row is not reproducible
     on this host. No production or harness code was modified.

Logs for all runs are under `/home/user/.oc2-data/tmp/opencode/stream-soak/`.
