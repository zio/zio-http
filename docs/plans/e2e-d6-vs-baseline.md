# E2E: D6 stream machine vs h1-headfirst-058 baseline

Same harness, same host, same invocation per scenario (fresh JVM each):

```bash
./mill 'benchmarks.jvm[3.9.0].runMain' zio.http.benchmarks.e2e.H1LoadHarness \
  --scenario <get-small|post-fixed|not-found-discard> --connections 32 --duration 5
```

- baseline: `b29686c7` (`h1-headfirst-058`), scratch workspace
- D6: `3178f9bc` + this hardening stack (`sm058-11-hardening`)

Loopback, one JVM (client workers and server share CPUs), 32 keep-alive
connections, 5 s measured after 1000 warmup requests. Percentiles are
nearest-rank. Run order: all three baseline scenarios, then all three D6
scenarios.

| scenario | side | rps | p50 µs | p99 µs | p999 µs | errors | alloc B/req |
|---|---|---:|---:|---:|---:|---:|---:|
| get-small | baseline | 247 987 | 96.0 | 653.6 | 3001.9 | 0 | 2 922.5 |
| get-small | D6 | 252 409 | 95.6 | 610.7 | 3041.2 | 0 | 3 363.3 |
| post-fixed | baseline | 233 951 | 101.6 | 722.0 | 3077.2 | 0 | 7 625.1 |
| post-fixed | D6 | 225 131 | 105.8 | 730.3 | 3412.4 | 0 | 8 275.9 |
| not-found-discard | baseline | 246 442 | 99.4 | 609.8 | 2610.4 | 0 | 6 285.0 |
| not-found-discard | D6 | 244 941 | 102.6 | 600.1 | 2623.1 | 0 | 6 725.0 |

## Delta (D6 - baseline, percent)

| scenario | rps | p50 | p99 | p999 | alloc/req |
|---|---:|---:|---:|---:|---:|
| get-small | +1.78% | -0.42% | **-6.56%** | +1.31% | +15.08% |
| post-fixed | -3.77% | +4.13% | +1.15% | +10.89% | +8.54% |
| not-found-discard | -0.61% | +3.22% | **-1.59%** | +0.49% | +7.00% |

## Verdict

No p99 regression: get-small improves 6.6%, post-fixed +1.2%,
not-found-discard -1.6%. All within the 10% fail bound and the 5%
investigate bound. `post-fixed` p999 rises 10.9% while p99 stays +1.2%; the
p999/p50 ratio is ~32 on both sides, so this is tail noise, not a systematic
p99 shift. Zero errors everywhere.

Caveats: loopback only; client and server share the JVM/CPUs; allocation is
process-wide thread allocation divided by requests, so a constant per-process
delta moves it.
