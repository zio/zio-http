---
id: compression
title: Compression
---

# Compression

ZIO HTTP 4 uses a portable streaming compression core with JVM backends. It supports
`gzip`, `deflate` (zlib-wrapped), `br` (Brotli), and `zstd` (Zstandard), including
stacked `Content-Encoding` chains on request decompression and client response
decompression.

## Server response compression

Server response compression is configured per `Connector`:

```scala
import zio.blocks.chunk.Chunk

import zio.http._

val connector = Connector(
  bind = BindAddress.localhost(8080),
  protocol = Protocol.H1C(),
  responseCompression = ResponseCompressionConfig.default,
)
```

`ResponseCompressionConfig.default` enables all codecs in server preference order
`zstd`, `br`, `gzip`, `deflate`; codecs unavailable on the active backend are skipped.
Each `CompressionAlgorithm` carries its own settings (`Gzip(level)`,
`Deflate(level)`, `Brotli(quality, window, mode)`, `Zstd(level)`). `enabled = false`
(or `ResponseCompressionConfig.disabled`) disables the transform.

The middleware honours `Accept-Encoding` q-values, explicit `q=0`, wildcards and the
`x-gzip` alias; ties use the configured algorithm order. It adds
`Vary: Accept-Encoding` to eligible responses, weakens strong ETags when a body is
transformed, strips stale `Content-Length`, and skips HEAD requests, 1xx/204/206/304
responses, `Content-Range`, `Cache-Control: no-transform`, `text/event-stream`,
already-encoded responses, bodies below `minBodyBytes`, and excluded media types.

## Server request decompression

```scala
val connector = Connector(
  bind = BindAddress.localhost(8080),
  protocol = Protocol.H1C(),
  requestDecompression = DecompressionConfig.serverDefault,
  maxRequestBodySize = 8L * 1024 * 1024,
)
```

Request decompression is disabled by default (`DecompressionConfig.disabled`). When
enabled, requests with `Content-Encoding: gzip`, `deflate`, `br`, or `zstd` (including
stacked chains such as `gzip, br`, decoded in reverse order) are decoded lazily before
handler dispatch. The effective output cap is
`min(maxDecompressedSize, Connector.maxRequestBodySize, Route.bodyLimit)`. Unknown
codings reject with `415 Unsupported Media Type` under `UnknownCodingPolicy.Reject`
(the default) and pass through unchanged under `PassThrough`. Corrupt, truncated, or
trailing data fail as `RequestBodyException.Malformed` on consumption;
over-cap output fails as `RequestBodyException.TooLarge`.

## Client response decompression

`ClientConfig.responseDecompression` defaults to `DecompressionConfig.clientDefault`
(enabled, all available codings, unknown codings passed through). All client legs add
`Accept-Encoding` using the configured codings the active backend supports unless the
caller already set the header. Response bodies with single or stacked
`Content-Encoding` values are decoded up to
`min(maxDecompressedSize, maxResponseBodySize)`. Use
`UnknownCodingPolicy.Reject` to fail unknown codings with `IOException`;
`DecompressionConfig.disabled` restores raw responses and stops advertising codings.

## Backends and performance

The JVM implementation includes a JDK `java.util.zip` backend for `gzip`/`deflate`
and an FFM backend over `libziohttp_compress` (zlib-ng, libbrotli, libzstd). The
native backend is selected automatically when the shared library is loadable from an
explicit system property, environment variable, or packaged classpath resource
(`/native/<os>-<arch>/libziohttp_compress.so`); relative working-directory paths are
not probed. When the library is unavailable, the JDK backend is used for
`gzip`/`deflate` and `br`/`zstd` are reported unavailable. Configure selection with
`-Dzio.http.compression.backend=auto|jdk|native` and supply the native library via
`-Dzio.http.compression.native.path` or `ZIO_HTTP_COMPRESSION_NATIVE_PATH`.

Build the native library from source with:

```bash
bash native/build.sh
```

The FFM binding uses only JDK 25 API and no reflection or ServiceLoader, so it is
native-image friendly. GraalVM reachability metadata is shipped in
`META-INF/native-image/zio/zio-http-compression/`; it registers the FFM downcalls
and includes the packaged `/native/<os>-<arch>/` resource. Pass
`--enable-native-access=ALL-UNNAMED` when building/running the image.

The Mill build compiles `native/build.sh` on demand for local source builds and
packages the host-platform library under `/native/<os>-<arch>/` in `zio-http-core`'s
JVM resources, so a normal `./mill` build/test finds it automatically without
environment variables. For published artifacts, CI builds the native library once
per supported platform (`linux-x86_64`, `linux-aarch64`, macOS universal
`darwin-x86_64`/`darwin-aarch64`, and `windows-x86_64`) and packages all of them
into the single `zio-http-core` jar; the pure Scala/JVM code is compiled only once.
At runtime the suitable library is selected from `/native/<os>-<arch>/`.
`native/build.sh` remains available for manual builds. Local source builds attempt
the host native build and fall back to the JDK `gzip`/`deflate` backend with a
warning if CMake or a C toolchain is missing; CI and published artifacts are strict
and require all native libraries. The Linux native libraries are built on Ubuntu
24.04 and require glibc 2.29 or newer; older distributions fall back to the JDK
`gzip`/`deflate` backend. ZStd encoding caps the encoder window at the default
decoder cap (`zstdWindowLogMax = 25`, 32 MiB), so every supported ZStd level
(1–22) round-trips with default decompression settings.

## Pre-1.0 breaking changes

- `ResponseCompressionConfig` now uses ordered per-codec `CompressionAlgorithm`
  values (`Gzip`, `Deflate`, `Brotli`, `Zstd`) instead of a single `level`.
- The `Compression` middleware facade (`Compression.middleware`,
  `Compression.decompressRequest`) is no longer public. Configure the server
  `Connector` fields `responseCompression` / `requestDecompression` instead, or use
  `ClientConfig.responseDecompression` for client decoding.
- `RequestDecompression` and `ResponseDecompression` are replaced by the unified
  `DecompressionConfig` (`enabled`, `allowedCodings`, `unknownCoding`,
  `maxDecompressedSize`, `maxChainLength` defaulting to 4, `zstdWindowLogMax`
  defaulting to 25). No compatibility shims or old encoded-config migration are
  provided.
- Server response compression and request decompression remain disabled by default.
  Client response decompression now defaults to `DecompressionConfig.clientDefault`
  (enabled, all available codings, unknown codings passed through); use
  `DecompressionConfig.disabled` for raw responses and no `Accept-Encoding` injection.
