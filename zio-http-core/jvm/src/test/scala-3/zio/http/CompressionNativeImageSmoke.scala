/*
 * Copyright 2026 the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package zio.http

import java.nio.charset.StandardCharsets

import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream

/** Smoke executable for GraalVM native-image + bundled native FFM library. */
object CompressionNativeImageSmoke {
  def main(args: Array[String]): Unit = {
    val payload = ("zio-http native-image compression smoke " * 200).getBytes(StandardCharsets.UTF_8)
    val codings = Vector(Coding.Gzip, Coding.Deflate, Coding.Brotli, Coding.Zstd)
    if (Compression.backendId != "native") {
      throw new IllegalStateException("expected native compression backend, got " + Compression.backendId)
    }
    codings.foreach { coding =>
      val algorithm = coding match {
        case Coding.Gzip    => CompressionAlgorithm.Gzip()
        case Coding.Deflate => CompressionAlgorithm.Deflate()
        case Coding.Brotli  => CompressionAlgorithm.Brotli(quality = 4)
        case Coding.Zstd    => CompressionAlgorithm.Zstd(level = 3)
      }
      val encoded   = Compression
        .encodeStream(algorithm, Stream.fromChunk(Chunk.fromArray(payload)))
        .runCollect
        .getOrElse(Chunk.empty)
        .toArray
      val decoded   = Compression.decodeBytes(
        Vector(coding),
        DecompressionConfig.default,
        1L << 20,
        encoded,
        limit => new RuntimeException("too large " + limit),
        detail => new RuntimeException(detail),
      )
      if (!decoded.sameElements(payload))
        throw new IllegalStateException("round-trip mismatch for " + coding.token)
    }
    println("NATIVE_IMAGE_COMPRESSION_SMOKE_OK " + Compression.backendId)
  }
}
