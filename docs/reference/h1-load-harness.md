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

## Performance regression gate

`.github/workflows/perf.yml` pins the loopback harnesses and the env-gated H2
load cells that the regular `testJvm` job does not run.

### Triggers and jobs

| Trigger | Behaviour |
| --- | --- |
| Push to `v4.x` | All three jobs. Every push build of the v4 line runs the gate. |
| `workflow_dispatch` | Optional inputs: `h1_scenarios`, `h1_connections` (default `8`), `h1_duration` (default `3` seconds), `h1_warmup` (default `300000` requests), `h2_bytes` (default `10485760`), `run_load`, `run_soak`, `soak_minutes` (default `3`). |
| Weekly `schedule` | Mondays 03:00 UTC, all three jobs. GitHub only dispatches scheduled workflows from the repository's default branch. |
| PR labelled `perf` | Same three jobs when a pull request carries the `perf` label. |
| `workflow_call` | Reusable: called by `.github/workflows/snapshot.yml` as its `perf` job. |

**Publish gate:** `snapshot.yml` runs this workflow as a required job (`perf`) before `publishSnapshot`, so a failing perf gate blocks snapshot publishing. Any other publishing job must call this workflow the same way (`uses: ./.github/workflows/perf.yml` + `needs: perf`) — nothing may publish when a gate fails.

Jobs:

- **`smoke`** (timeout 20 min): compiles `benchmarks.jvm[3.9.0]`, resolves `runClasspath` once and runs the harnesses with `java -cp` (one automatic retry if a harness exits non-zero; mill's forked `runMain` was observed to exit 1 intermittently after a complete table), then runs
  `H1LoadHarness` for `get-small`, `post-fixed`, `not-found-discard` with 8
  connections, 3 s measured per scenario and a 300 000-request warmup budget
  (`--warmup` is a request count, not seconds; it is about 3 s per scenario at
  8 connections on a 12-thread dev box and longer on CI runners), then runs
  `H2StreamingBodyHarness` for a 10 MiB body with `-Xmx1g` (20 iterations,
  3 warmups). Both tables are written to `$GITHUB_STEP_SUMMARY`.
- **`load`** (timeout 35 min): `H2_LOAD_FULL=1` runs
  `H2FlowControlConformanceSpec` (step timeout 20 min; includes the 2 GiB
  sequential cumulative run) and `H2WindowUpdateLoadSpec` (step timeout
  10 min; includes the eight concurrent 1 MiB streams cell).
- **`soak`** (timeout 20 min): `H2_SOAK_MINUTES=3 H2_SOAK_UPLOADS=256` runs
  `H2SoakMixedSpec` (step timeout 12 min). `H2_SOAK_UPLOADS=256` bounds the
  trailing cumulative phase; the full 2 GiB cumulative cell is already in the
  `load` job.

### Manual commands (same flags as the workflow)

```bash
mkdir -p target/logs
./mill 'benchmarks.jvm[3.9.0].compile'
./mill 'benchmarks.jvm[3.9.0].runMain' zio.http.benchmarks.e2e.H1LoadHarness \
  --scenario get-small --scenario post-fixed --scenario not-found-discard \
  --connections 8 --duration 3 --warmup 300000 --json target/logs/h1-load.json
JDK_JAVA_OPTIONS='-Xms256m -Xmx1g -Dfile.encoding=UTF-8' JAVA_TOOL_OPTIONS='-Xmx1g' \
  ./mill 'benchmarks.jvm[3.9.0].runMain' zio.http.benchmarks.e2e.H2StreamingBodyHarness \
  --bytes 10485760 --iterations 20 --warmup 3
H2_LOAD_FULL=1 ./mill 'serverLoom.jvm[3.9.0].test.testOnly' 'zio.http.h2.H2FlowControlConformanceSpec'
H2_LOAD_FULL=1 ./mill 'serverLoom.jvm[3.9.0].test.testOnly' 'zio.http.h2.H2WindowUpdateLoadSpec'
H2_SOAK_MINUTES=3 H2_SOAK_UPLOADS=256 ./mill 'serverLoom.jvm[3.9.0].test.testOnly' 'zio.http.h2.H2SoakMixedSpec'
```

`check-perf-smoke.sh` and `check-perf-load.sh` in `.github/scripts/` enforce the
thresholds below against the logged outputs.

### Enforced thresholds

| Gate | Threshold | Evidence and headroom |
| --- | --- | --- |
| H1 smoke | Every selected scenario has `errors == 0` and `requests > 0` | Harness exits non-zero on request errors; JSON re-check prevents a partial report. Zero errors is deterministic. |
| H2 `/buffered` `toChunk` allocation | `allocated/req` ≤ 80 MB | Evidence: 49.65 MB for a 10 MiB body (`docs/plans/h2-streaming-body-evidence.md`), ~1.6x headroom. The previous quadratic accumulation would allocate ~3 GB over 640 frames. |
| H2 `/stream` max peak heap | `max peak heap` ≤ 96 MB | Evidence: 41.55 MB with `-Xmx1g`; ~2.3x headroom for heap-sampling and shared-JVM noise. |
| H2 load cells | Zero resets, zero GOAWAY, every stream/request completes with status 200 and exact byte count | Asserted by the specs; re-checked from the printed lines by `check-perf-load.sh`. |
| 2 GiB cumulative | WU wire bytes ≤ 0.1% of body bytes (9 B per WINDOW_UPDATE frame) | Spec asserts `wuWireBytes <= totalBytes / 1000`; evidence recorded 459 576 B on 2 147 483 648 B = 0.021%, ~4.7x below the cap. |
| Mixed soak | `h1Errors=0`, no unexpected upload errors/resets/GOAWAY | Asserted by `H2SoakMixedSpec`; re-checked from its `FINAL` line. |

### Report-only metrics

- H1 throughput, latency percentiles, allocation/request and GC time: the client
  workers and server share one loopback JVM and one CI CPU allocation, so these
  vary with runner scheduling and JIT timing. They are published in the summary
  as trend evidence, not used as a pass/fail gate.
- H2 p50/p99 latency, `/stream` allocation/request and `/buffered` peak heap:
  same shared-JVM/sampling noise. Only the two ceilings above are gated.
- Soak WU/DATA ratio range and old-gen growth: the suite still asserts its own
  generous bounds (`ratio` in [0.25, 2.0], old-gen growth < 256 MiB), but the
  workflow only enforces the zero-error checks to avoid flaky CI failures.
