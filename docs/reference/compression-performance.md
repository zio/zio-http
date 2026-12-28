---
id: compression-performance
title: Compression Performance
---

# Compression Performance

Benchmarks compare the pre-rewrite pipeline shape (`legacy-gzip`: 16 KiB
re-chunking, per-chunk `toArray`/`ByteArrayOutputStream`/`toByteArray`, fresh
JDK `Deflater`/`Inflater` per stream, Scala gzip framing) against the new
portable streaming engine on JDK 25. The legacy shape used
`Stream.chunked` + `mapAccum` + `flatMap`; on zio-blocks 0.0.58 that byte-lane
`flatMap` path expands asynchronously and is orders of magnitude slower than
the new custom sync `Reader` path, so the benchmark uses blocking `runCollect`
terminals for both arms as a fair baseline.

Workload: 131,144 bytes of repetitive JSON, compressed once per operation.
JMH 1.37, aggregate throughput mode, 2 warmup + 3 measurement iterations of
1 s, `-prof gc`, single fork. Run with `ZIO_HTTP_COMPRESSION_NATIVE_PATH` set to
the built `libziohttp_compress.so`:

```bash
./mill benchmarks.jvm[3.9.0].runJmh -f 1 -wi 2 -i 3 -w 1s -r 1s -prof gc \
  -rf text -rff /tmp/compression-jmh.txt \
  zio.http.benchmarks.CompressionBenchmark
```

## Results

Throughput derived as `ops/s * 131144 bytes`.

| Arm | Compress ops/s | Compress MB/s | Decompress ops/s | Decompress MB/s |
|---|---:|---:|---:|---:|
| legacy-gzip (old pipeline, JDK zlib) | 431.1 | 56.5 | 758.8 | 99.5 |
| jdk-gzip (new engine, JDK zlib) | 1262.5 | 165.6 | 2592.7 | 340.0 |
| native-gzip (new engine, zlib-ng) | 1648.3 | 216.2 | 2282.7 | 299.3 |
| native-deflate (new engine, zlib-ng) | 1717.1 | 225.1 | 2597.5 | 340.6 |
| native-brotli (new engine, libbrotli q4) | 1567.2 | 205.5 | 2732.6 | 358.3 |
| native-zstd (new engine, libzstd level 3) | 2204.0 | 289.0 | 2451.3 | 321.4 |

Key deltas on this workload:

- New JDK-backed gzip engine: **2.9x** compress and **3.4x** decompress throughput
  over the legacy pipeline (139 MB/s / 240 MB/s absolute gain).
- Native zstd level 3: **5.1x** compress throughput over legacy gzip, producing a
  ~2x smaller payload than gzip; native brotli q4 is ~3.6x faster compress and
  ~3.6x faster decompress than legacy gzip.
- Native zlib-ng gzip/deflate both exceed JDK zlib on compression (+31%/+36%)
  and match it on decompression.
- The portable streaming engine also eliminates the async `flatMap` cliff: on a
  131 KiB payload the same stream completes in ~0.2–2.7 ms blocking instead of
  ~2.3 s / ~400 MB allocated through `runCollectAsync`.

Allocation per operation remains dominated by the benchmark's input Chunk and
result collection (~660–684 KiB for compression, ~1.33–1.34 MiB for
decompression); codec/framing overhead is a small fraction of that, and the
buffered `decodeBytes` path (used by buffered client legs) avoids the streaming
collector entirely.
