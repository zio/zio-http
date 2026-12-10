# Load evidence: HTTP/2 receive credit (`sm058-09`)

Evidence of record for the inbound flow-control work in the stream-machine stack,
captured on `sm058-09-h2-wu-flood-load` (parent `2bf563b0`).

## Why a raw client is the evidence

`h2load`, `wrk` and `nghttp` are **not installed** in this environment
(`command -v h2load wrk nghttp` returns nothing, and no package manager
network access is available). The raw window-honouring client used by the H2
suites is therefore the evidence of record: it performs a real handshake
(preface, SETTINGS exchange, HPACK), advertises nothing the server did not
advertise, and — unlike a load generator that ignores flow control — it only
makes progress when the server actually returns `WINDOW_UPDATE` credit.

Two harnesses, both in `zio-http-server-loom/src/test/scala/zio/http/h2/`:

| harness | role |
|---|---|
| `H2RawWindowClient` (frozen, PR2) | conformance peer: maximum-size DATA frames, tracks both send windows |
| `SlicedH2Client` (new) | fixed DATA slice size, frame-ordered event log, N streams round-robin on one connection |

Environment: Linux (this container), JDK 25 (Temurin), mill 1.1.7,
`serverLoom` Scala 3.9.0, plaintext h2c over `127.0.0.1` (loopback, ephemeral
port), no TLS, no proxy, no artificial latency. Everything below is a single
JVM process on one host; absolute throughput numbers are therefore *loopback
upper bounds for the server's own accounting*, not network benchmarks.

Reproduce with:

```bash
./mill 'serverLoom.jvm[3.9.0].test.testOnly' 'zio.http.h2.H2WindowUpdateLoadSpec'
./mill 'serverLoom.jvm[3.9.0].test.testOnly' 'zio.http.h2.H2WindowUpdateFloodBoundSpec'
./mill 'serverLoom.jvm[3.9.0].test.testOnly' 'zio.http.h2.H2UploadBeyondAdvertisedWindowSpec'
```

## Results on this tip

Advertised receive windows: per-stream `INITIAL_WINDOW_SIZE = 65535`, no
connection-level `WINDOW_UPDATE` at setup (RFC default `65535` enforced with a
1 MiB tolerance ceiling). Credit is emitted at half a window: 32768 bytes per
stream, 32768 bytes at the connection level.

### 1 MiB single-stream upload (16 KiB DATA frames)

| metric | value |
|---|---|
| body | 1 048 576 B |
| DATA frames sent | 65 |
| per-stream `WINDOW_UPDATE` frames | 25 |
| per-stream WU bytes | 1 015 796 |
| connection `WINDOW_UPDATE` frames | 26 |
| connection WU bytes | 1 048 576 |
| elapsed | 44–172 ms |

The 25 stream WUs carry 1 015 796 bytes: every increment is at least 32768,
batches coalesce several threshold crossings into one frame, and the terminal
16384 bytes are returned at the connection level only (no per-stream credit may
follow `END_STREAM`). The count is therefore *bounded* by `ceil(1 MiB / 32768) =
32`, not equal to it.

### 1 MiB × 8 concurrent streams, one connection

| metric | value |
|---|---|
| total body | 8 388 608 B |
| DATA frames sent | 526–551 |
| per-stream WU frames (s1..s15) | 31, 31, 29, 25, 30, 29, 25, 23 in the recorded run (20–31 across runs) |
| per-stream WU bytes | 999 393 – 1 048 573 (each ≤ its own 1 MiB body) |
| connection WU frames | 158–191 |
| elapsed | 4.0–4.6 s |

Per-stream credit stays per stream (no stream is credited beyond its own
bytes), while the connection-level credit tracks the summed dequeue progress:
one connection WU per half window of *all* streams, not per stream.

### WINDOW_UPDATE flood bound: 256 KiB body in 1-byte DATA frames

| metric | value |
|---|---|
| body | 262 144 B |
| DATA frames sent | 262 144 |
| per-stream `WINDOW_UPDATE` frames | **4** |
| per-stream WU bytes | 231 435 – 262 140 |
| connection WU frames | 4 |
| elapsed | 4.6–4.8 s |

**WU : DATA ratio = 4 : 262 144 = 1 : 65 536.** Credit is amortised at
half-window byte batches, never at frames: the peer chooses its fragment size,
but its fragment size no longer chooses how many frames the server writes back.
No per-stream `WINDOW_UPDATE` is emitted after the peer's `END_STREAM`.

The increment sizes vary between runs (231 435 vs 262 140 above) because a
dequeue batch is "everything already queued when the reader last blocked", and
that is timing-dependent. The *bound* is not: at most one per-stream
`WINDOW_UPDATE` per dequeue batch, and at most one per 32768 bytes.

## What the same cells showed before this commit

Both cells are new, and both failed against the pre-`sm058-09` tip:

1. **1-byte trickle killed the connection.** The mux inbound queue is bounded by
   frame *count* (256 messages) while flow control is bounded by *bytes*: 1 KiB
   of a legal 64 KiB window is already 1024 frames. The reader hit
   `MuxError.QueueFull`, `offerInbound` turned it into a connection-fatal
   `protocolError`, and the client saw `SocketException: Connection reset by
   peer` before one third of the body was sent.
2. **8 concurrent 1 MiB uploads deadlocked.** Each stream stayed under its own
   32768 half-window threshold, so no stream-level credit was ever due; the
   connection credit pool was only fed *by stream-level emissions*, so it stayed
   empty too. The peer spent the 65535 connection window after 4 DATA frames,
   nothing credited it back, and all eight streams were reset with
   `StreamTimeout` after the body deadline (observed: 4 DATA frames, 0
   `WINDOW_UPDATE`, 10 s).

The fix (per-batch credit coalescing, connection pool fed at dequeue, bounded
queue backpressure instead of a connection error) is what the numbers above
measure.

## Caveats

- **Loopback only.** No RTT, no loss, no bandwidth-delay product, no TLS
  record layer. These numbers bound the server's credit accounting, not a
  network deployment.
- **Single client thread.** `SlicedH2Client` drives all streams from one
  thread, so it cannot saturate the server; 8 × 1 MiB in ~4.3 s is a
  client-throughput artefact as much as a server one.
- **No handler work.** The routes count bytes and return a decimal length, so
  no application CPU, allocation or I/O is in the measurement.
- **Warm/cold JVM.** No warmup loop and no JMH; timing columns are single-shot
  observations, quoted as ranges across runs rather than medians.
- **Batch boundaries are timing-dependent**, so WU *counts* move by a few
  frames between runs while the byte-level amortisation bound does not.

## Assertions that keep this honest

The numbers are also wired as assertions, so the evidence cannot silently rot:

- `H2WindowUpdateLoadSpec` — 1 MiB single stream: completes, per-stream WU count
  ≤ `ceil(body / 32768)`, every increment ≥ 32768, WU bytes ≤ body; 8-stream
  variant: every stream completes with the right body count, no reset, no
  GOAWAY, no stream credited beyond its own bytes.
- `H2WindowUpdateFloodBoundSpec` — trickle: completes with one DATA frame per
  byte, WU count × 32768 ≤ body, WU frames ≤ DATA frames / 1000, no stream WU
  after the response headers; plus a unit cell pinning that the credit
  threshold never exceeds the advertised window.
- `H2UploadBeyondAdvertisedWindowSpec` (frozen) — the 1 MiB upload still
  completes, so the bound did not reintroduce the 64 KiB stall.
