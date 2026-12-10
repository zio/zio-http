# H1 end-to-end loopback load harness

The `zio-http-benchmarks` module's JMH benchmarks time one codec or dispatch step
at a time. `zio.http.benchmarks.e2e.H1LoadHarness` complements them with a real
end-to-end loop (no external load generator required): it binds a `LoomServer`
with a cleartext `Protocol.H1C` connector on loopback, opens one blocking TCP
socket per worker thread, keeps every connection alive, and times complete
request/response cycles.

## Run

```bash
./mill 'benchmarks.jvm[3.9.0].runMain' zio.http.benchmarks.e2e.H1LoadHarness \
  --scenario get-small --scenario post-fixed \
  --connections 32 --requests 20000 --warmup 1000 --payload 1024 \
  --json target/logs/h1-load.json
```

Use `--duration <seconds>` instead of `--requests` for a time-boxed steady-state
run. `--scenario all` selects every scenario below; `--scenario` may be repeated.

| Scenario              | Wire shape                                                              |
| --------------------- | ----------------------------------------------------------------------- |
| `get-small`           | keep-alive `GET /small`, fixed two-byte response body                   |
| `post-fixed`          | `POST /fixed` with a fixed `Content-Length` request body                |
| `get-chunked`         | `GET /stream`, unknown-length body written as `Transfer-Encoding: chunked` |
| `pipelined-pair`      | two `GET /small` requests written in one `write`, two responses read    |
| `not-found-discard`   | `POST /missing` with a body the engine discards after rejecting the route |

## Method

- The clock starts immediately before the first request byte is written and
  stops after the last response byte (including the chunked terminator) has been
  parsed. Socket setup, TCP connect and warmup requests are outside the timed
  region. `--warmup` is a total budget distributed over the connections.
- Throughput is measured requests divided by the wall time from releasing the
  workers to the last worker finishing. Pipelined pairs count both requests.
- Percentiles are nearest-rank (`ceil(q * n)`, clamped). `pipelined-pair`
  percentiles are per pair; every other scenario's are per request.
- GC count/time come from the JVM's `GarbageCollectorMXBean`s. A scenario whose
  collectors were paused for at least 10% of the measured wall time is flagged
  as possibly GC-dominated.
- Allocation is read from `ThreadMXBean.getThreadAllocatedBytes` over all live
  platform threads when the JVM exposes it; otherwise the table prints `n/a`.

## Caveats

- Loopback only: no NIC, no kernel bypass, no independent load generator.
- Client workers and the server share one JVM and the same CPUs, so the numbers
  measure the combined cost, not server capacity on dedicated hardware.
- Latency includes the client-side response parser and syscall time.
- Responses written in several TCP segments (`get-chunked`, `pipelined-pair`)
  can hit Linux's 40 ms delayed-ACK timer when the peer does not ACK promptly.
  The harness flags a p50 in that band instead of presenting kernel timer
  latency as engine cost.
- Fixed request counts include JIT warmup in the sample; prefer `--duration`
  for steady-state comparisons.
- Scenarios in one invocation run sequentially, so later scenarios also benefit
  from the earlier ones' JIT warmup. Prefer one scenario per process when the
  ordering matters.
