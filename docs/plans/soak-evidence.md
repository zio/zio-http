# Mixed soak evidence (D6 hardening)

Command (single JVM, loopback, one H2 listener + one H1 listener):

```bash
H2_SOAK_MINUTES=10 H2_SOAK_UPLOADS=2048 \
  ./mill 'serverLoom.jvm[3.9.0].test.testOnly' 'zio.http.h2.H2SoakMixedSpec'
```

Tip: `sm058-11-hardening` (`ef18cfb5`) + e2e commit. Duration 803 s total:
10 minutes of mixed load, then the 2 GiB cumulative run (200 s).

Mixed load per round: 8 concurrent 1 MiB H2 uploads on one connection,
continuous H1 GET/POST keep-alive load on two connections, and an aborted H2
upload (HEADERS + DATA, then `RST_STREAM(CANCEL)`, then a stray DATA tail)
every fifth round.

## Timeline (one sample per 10 rounds)

| t left | round | uploads | H2 GiB | DATA | WU | WU/DATA | round ms | H1 reqs | H1 errs | aborts | old-gen Δ MiB |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 595 | 0 | 8 | 0.008 | 533 | 393 | 0.737 | 4265 | 23 800 | 0 | 1 | 5.5 |
| 555 | 10 | 88 | 0.086 | 534 | 376 | 0.704 | 3831 | 299 330 | 0 | 3 | 10.6 |
| 515 | 20 | 168 | 0.164 | 528 | 372 | 0.705 | 4559 | 580 186 | 0 | 5 | 11.4 |
| 476 | 30 | 248 | 0.242 | 533 | 378 | 0.709 | 4033 | 855 013 | 0 | 7 | 12.2 |
| 434 | 40 | 328 | 0.320 | 539 | 379 | 0.703 | 3696 | 1 150 618 | 0 | 9 | 13.1 |
| 394 | 50 | 408 | 0.398 | 534 | 380 | 0.712 | 3990 | 1 433 322 | 0 | 11 | 13.9 |
| 351 | 60 | 488 | 0.477 | 527 | 372 | 0.706 | 4607 | 1 727 438 | 0 | 13 | 14.9 |
| 312 | 70 | 568 | 0.555 | 529 | 373 | 0.705 | 4189 | 1 992 010 | 0 | 15 | 15.9 |
| 272 | 80 | 648 | 0.633 | 539 | 386 | 0.716 | 3418 | 2 254 128 | 0 | 17 | 16.7 |
| 233 | 90 | 728 | 0.711 | 530 | 378 | 0.713 | 4297 | 2 519 208 | 0 | 19 | 17.5 |
| 188 | 100 | 808 | 0.789 | 529 | 371 | 0.701 | 4603 | 2 811 894 | 0 | 21 | 18.2 |
| 147 | 110 | 888 | 0.867 | 529 | 380 | 0.718 | 3785 | 3 080 113 | 0 | 23 | 19.1 |
| 106 | 120 | 968 | 0.945 | 528 | 377 | 0.714 | 3964 | 3 350 989 | 0 | 25 | 19.8 |
| 66 | 130 | 1 048 | 1.023 | 528 | 370 | 0.701 | 5148 | 3 615 150 | 0 | 27 | 20.6 |
| 26 | 140 | 1 128 | 1.101 | 525 | 378 | 0.720 | 3990 | 3 874 595 | 0 | 29 | 21.3 |

Final: 148 rounds, 1 184 uploads, **1 241 513 984 B** of H2 bodies,
78 426 DATA frames, 55 636 WU frames, WU/DATA range **0.690–0.737**,
4 060 946 H1 requests, 0 H1 errors, 30 aborted uploads, 0 unexpected
client-observed errors, old-gen delta **34.6 MiB** over 13.4 min and 3.4 GB
of combined traffic.

## 2 GiB cumulative stream

| metric | value |
|---|---|
| uploads | 2 048 × 1 MiB = 2 147 483 648 B |
| DATA frames | 133 226 |
| per-stream WU frames | 51 064 |
| WU wire bytes (9 B each) | 459 576 (0.021% of body) |
| elapsed | 200 239 ms |
| failures / resets / GOAWAY | 0 / 0 / 0 |

## Verdict

- **WU flood bound stable**: the per-round WU/DATA ratio stays inside
  0.69–0.74 from round 0 to round 140; it neither rises with stream count nor
  with cumulative bytes. At 2 GiB the WU wire overhead is 0.021% of body.
- **No window decay**: every round's eight uploads and all 2 048 cumulative
  uploads completed with the exact body count; no reset, GOAWAY or timeout.
- **No deadlock**: every round returned; the whole run finished inside the
  45-minute test timeout with room to spare.
- **Memory bounded**: old-gen grew from 5.5 MiB to 34.6 MiB over the run
  (including the 2 GiB phase) — about 1% of the mixed body bytes, far below
  the 256 MiB guard. There is no runaway retention trend.
- **Zero unexpected errors**: the only server log lines are the expected
  `StreamClosed` handler errors for the 30 intentionally aborted uploads.
