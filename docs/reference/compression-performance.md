---
id: compression-performance
title: Compression Performance
---

# Compression Performance

Benchmark comparing the pre-rewrite pipeline shape (`legacy-gzip`) against the
new portable streaming engine on JDK 25.0.2+10-LTS (Temurin). The legacy arm
mirrors the old code shape: 16 KiB re-chunking, per-chunk `toArray` /
`ByteArrayOutputStream` / `toByteArray`, fresh JDK `Deflater`/`Inflater` per
stream, Scala gzip framing with CRC32/ISIZE validation, and
`Stream.chunked` + `mapAccum` + `flatMap`. Blocking `runCollect` terminals are
used for both arms so the comparison measures codec + pipeline work rather than
the separately measured zio-blocks async byte-lane `flatMap` overhead.

Workload: one repetitive JSON payload, 131,144 bytes, compressed once per
operation. Compressed sizes: gzip 4,295 B (JDK zlib) / 4,333 B (zlib-ng);
deflate 4,321 B (zlib-ng); Brotli q4 1,997 B; Zstd level 3 2,007 B (~2.1x
smaller than gzip on this payload).

JMH 1.37, `Throughput` mode, 2 forks, 3 warmup + 5 measurement iterations of
500 ms per fork, `-prof gc`, single-threaded:

```bash
ZIO_HTTP_COMPRESSION_NATIVE_PATH=$PWD/native/build/libziohttp_compress.so \
  ./mill benchmarks.jvm[3.9.0].runJmh -f 2 -wi 3 -i 5 -w 500ms -r 500ms \
  -prof gc -rf text -rff /tmp/compression-jmh.txt \
  zio.http.benchmarks.CompressionBenchmark
```

## Results

Throughput is `ops/s * 131144 bytes / 1e6`; intervals are the 99.9% JMH error
intervals over 10 samples (2 forks x 5 iterations).

| Arm | Compress ops/s | Compress MB/s | Decompress ops/s | Decompress MB/s |
|---|---:|---:|---:|---:|
| legacy-gzip (old pipeline, JDK zlib) | 516.2 ± 28.1 | 67.7 | 829.5 ± 38.6 | 108.8 |
| jdk-gzip (new engine, JDK zlib) | 1647.3 ± 53.4 | 216.0 | 2769.7 ± 557.9 | 363.2 |
| native-gzip (new engine, zlib-ng) | 2383.2 ± 51.9 | 312.5 | 3149.3 ± 370.3 | 413.0 |
| native-deflate (new engine, zlib-ng) | 2312.8 ± 101.5 | 303.3 | 2954.5 ± 576.6 | 387.5 |
| native-brotli (new engine, libbrotli q4) | 2017.2 ± 158.6 | 264.6 | 3161.9 ± 497.2 | 414.7 |
| native-zstd (new engine, libzstd level 3) | 3120.4 ± 173.2 | 409.2 | 3337.3 ± 448.7 | 437.7 |

Observations supported by this run:

- New JDK-backed gzip engine: **3.2x** compress and **3.3x** decompress
  throughput over the legacy pipeline (+148 MB/s compress, +254 MB/s
  decompress on this payload).
- Native zstd level 3: **6.0x** compress and **4.0x** decompress throughput
  over legacy gzip, while producing ~2.1x smaller payloads.
- Native zlib-ng gzip/deflate compression is clearly faster than JDK zlib on
  this payload (312.5 vs 216.0 MB/s and 303.3 vs 216.0 MB/s; error intervals
  are separated). Decompression differences between JDK zlib and the native
  codecs are inside overlapping error intervals and are treated as parity here,
  not as a proven win.
- Allocation per operation is dominated by the benchmark's input `Chunk` and
  result collection: legacy/JDK arms allocate 684,139 / 674,298 B/op compress
  and 1,340,369 / 1,337,682 B/op decompress, native arms 593,618–610,722 B/op
  compress and 1,260,210–1,273,263 B/op decompress. Native sessions are pooled
  (bounded `NativeSessionPool`, `zcc_reset`) and save ~60–80 kB/op of
  session/scratch churn versus the unpooled path.

## Scope and caveats

- This is a single repetitive-JSON payload at one size; incompressible and
  small-body workloads are not covered by this report.
- The buffered `decodeBytes` API (used by buffered client legs) is not measured
  here; only the streaming path is benchmarked.
- JMH forks measure a fork JVM with pooling warmed up; session-creation cost is
  not isolated.
- The legacy arm is a faithful reimplementation of the old pipeline shape,
  not the deleted classes, and now validates gzip CRC32/ISIZE/trailer like the
  new code. The old pipeline's async `flatMap` path is not comparable: the same
  131 KiB stream took ~2.3 s / ~400 MB allocated through `runCollectAsync` with
  the old `Stream.flatMap` shape, versus the new custom sync `Reader` adapter.
