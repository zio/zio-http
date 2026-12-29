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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.{DeflaterOutputStream, GZIPInputStream, GZIPOutputStream, InflaterInputStream}

import zio.blocks.async.block
import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream
import zio.http.compression.{
  ByteSink,
  CompressionBackend,
  CompressionBackendLoader,
  CompressionEngine,
  DeflateFramingDecoderStage,
  JdkBackend,
  JdkChecksumProvider,
  JdkDeflateDecoder,
  NativeBackend,
  StreamCompression,
}
import zio.test.TestAspect.sequential
import zio.test._

object CompressionCodecSpec extends ZIOSpecDefault {

  private val Payloads: List[String] = List(
    "",
    "a",
    "hello compressed world " * 300,
    "{\"id\":123,\"name\":\"zio-http\",\"tags\":[\"fast\",\"streaming\"]}" * 500,
  )

  private val backend = CompressionBackendLoader.selected

  private def streamOf(bytes: Array[Byte]): Stream[Nothing, Byte] =
    Stream.fromChunk(Chunk.fromArray(bytes))

  private def collect(stream: Stream[Nothing, Byte]): Array[Byte] =
    stream.runCollectAsync.block match {
      case Right(chunk) => chunk.toArray
      case Left(error)  => throw error
    }

  private def encode(algorithm: CompressionAlgorithm, bytes: Array[Byte]): Array[Byte] =
    collect(Compression.encodeStream(algorithm, streamOf(bytes)))

  private def decode(
    codings: Chunk[Coding],
    config: DecompressionConfig,
    cap: Long,
    bytes: Array[Byte],
  ): Array[Byte] =
    collect(
      Compression.decodeStream(
        codings,
        config,
        cap,
        streamOf(bytes),
        limit => RequestBodyException.TooLarge(limit),
        detail => RequestBodyException.Malformed(detail),
      ),
    )

  private def decodeBytes(
    codings: Chunk[Coding],
    config: DecompressionConfig,
    cap: Long,
    bytes: Array[Byte],
  ): Array[Byte] =
    Compression.decodeBytes(
      codings,
      config,
      cap,
      bytes,
      limit => RequestBodyException.TooLarge(limit),
      detail => RequestBodyException.Malformed(detail),
    )

  private def gzipJdk(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val gz  = new GZIPOutputStream(out)
    gz.write(bytes)
    gz.finish()
    gz.close()
    out.toByteArray
  }

  private def deflateJdk(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val d   = new DeflaterOutputStream(out)
    d.write(bytes)
    d.finish()
    d.close()
    out.toByteArray
  }

  private def gunzipJdk(bytes: Array[Byte]): Array[Byte] = {
    val in = new GZIPInputStream(new ByteArrayInputStream(bytes))
    try in.readAllBytes()
    finally in.close()
  }

  private def inflateJdk(bytes: Array[Byte]): Array[Byte] = {
    val in = new InflaterInputStream(new ByteArrayInputStream(bytes))
    try in.readAllBytes()
    finally in.close()
  }

  private def thrown(body: => Any): Option[Throwable] =
    try {
      body
      None
    } catch {
      case t: Throwable => Some(t)
    }

  def spec = suite("CompressionCodecSpec")(
    suite("config")(
      test("validates parameters and round-trips schemas") {
        val config = ResponseCompressionConfig(
          algorithms = Chunk(
            CompressionAlgorithm.Zstd(level = 5),
            CompressionAlgorithm.Brotli(quality = 6, window = 20, mode = BrotliMode.Text),
            CompressionAlgorithm.Gzip(level = 9),
            CompressionAlgorithm.Deflate(level = 1),
          ),
          minBodyBytes = 512L,
          mimeTypes = Some(Set("text/*", "application/json")),
        )
        val dec    = DecompressionConfig(
          allowedCodings = Chunk(Coding.Zstd, Coding.Brotli, Coding.Gzip),
          unknownCoding = UnknownCodingPolicy.Reject,
          maxDecompressedSize = 4096L,
          maxChainLength = 3,
          zstdWindowLogMax = 20,
        )
        assertTrue(
          ResponseCompressionConfig.schema.fromDynamicValue(
            ResponseCompressionConfig.schema.toDynamicValue(config),
          ) == Right(config),
          DecompressionConfig.schema.fromDynamicValue(DecompressionConfig.schema.toDynamicValue(dec)) == Right(dec),
          thrown(CompressionAlgorithm.Gzip(-1)).exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(CompressionAlgorithm.Brotli(quality = 12)).exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(CompressionAlgorithm.Zstd(level = 0)).exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(
            ResponseCompressionConfig(algorithms = Chunk(CompressionAlgorithm.Gzip(), CompressionAlgorithm.Gzip())),
          )
            .exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(DecompressionConfig(maxDecompressedSize = 0L)).exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(DecompressionConfig(maxChainLength = 0)).exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(DecompressionConfig(zstdWindowLogMax = 9)).exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(DecompressionConfig(zstdWindowLogMax = 32)).exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(DecompressionConfig(allowedCodings = Chunk(Coding.Gzip, Coding.Gzip)))
            .exists(_.isInstanceOf[IllegalArgumentException]),
          thrown(ResponseCompressionConfig(minBodyBytes = -1L)).exists(_.isInstanceOf[IllegalArgumentException]),
          Coding.fromToken("x-gzip") == Some(Coding.Gzip),
          Coding.fromToken("unknown") == None,
        )
      },
      test("backend loader honours explicit selection") {
        val previous = Option(System.getProperty("zio.http.compression.backend"))
        try {
          System.setProperty("zio.http.compression.backend", "jdk")
          val jdk             = CompressionBackendLoader.selected eq JdkBackend
          System.setProperty("zio.http.compression.backend", "native")
          val nativeSelection = CompressionBackendLoader.selected eq NativeBackend
          assertTrue(jdk, nativeSelection)
        } finally
          previous match {
            case Some(value) => System.setProperty("zio.http.compression.backend", value)
            case None        => System.clearProperty("zio.http.compression.backend")
          }
      },
    ),
    suite("portable engine")(
      test("round-trips every available coding through stream and buffered paths") {
        val candidates = List(
          CompressionAlgorithm.Gzip(),
          CompressionAlgorithm.Deflate(level = 1),
          CompressionAlgorithm.Brotli(quality = 4),
          CompressionAlgorithm.Zstd(level = 3),
        )
        val algorithms = candidates.filter(a => backend.supports(a.coding))
        val results    = for {
          algo <- algorithms
          text <- Payloads
        } yield {
          val bytes  = text.getBytes(StandardCharsets.UTF_8)
          val coded  = encode(algo, bytes)
          val stream = decode(Chunk(algo.coding), DecompressionConfig.default, 1L << 20, coded)
          val direct = decodeBytes(Chunk(algo.coding), DecompressionConfig.default, 1L << 20, coded)
          stream.sameElements(bytes) && direct.sameElements(bytes)
        }
        assertTrue(
          algorithms.exists(_.coding == Coding.Gzip),
          algorithms.exists(_.coding == Coding.Deflate),
          algorithms.exists(_.coding == Coding.Brotli) == backend.supports(Coding.Brotli),
          algorithms.exists(_.coding == Coding.Zstd) == backend.supports(Coding.Zstd),
          results.forall(identity),
        )
      },
      test("round-trips ZStd levels 20-22 within the default decoder window") {
        if (!backend.supports(Coding.Zstd)) assertTrue(true)
        else {
          val bytes   = Payloads.last.getBytes(StandardCharsets.UTF_8)
          val results = (20 to 22).map { level =>
            val coded     = encode(CompressionAlgorithm.Zstd(level = level), bytes)
            val viaStream = decode(Chunk(Coding.Zstd), DecompressionConfig.default, 1L << 20, coded)
            val viaBytes  = decodeBytes(Chunk(Coding.Zstd), DecompressionConfig.default, 1L << 20, coded)
            viaStream.sameElements(bytes) && viaBytes.sameElements(bytes)
          }
          assertTrue(results.forall(identity))
        }
      },
      test("rejects ZStd frames whose window exceeds zstdWindowLogMax") {
        if (!backend.supports(Coding.Zstd)) assertTrue(true)
        else {
          val bytes = Payloads.last.getBytes(StandardCharsets.UTF_8)
          val coded = encode(CompressionAlgorithm.Zstd(level = 3), bytes)
          val error = thrown(
            decodeBytes(
              Chunk(Coding.Zstd),
              DecompressionConfig.default.copy(zstdWindowLogMax = 10),
              1L << 20,
              coded,
            ),
          )
          assertTrue(error.exists(_.isInstanceOf[RequestBodyException]))
        }
      },
      test("round-trips stacked mixed codings when the backend supports them") {
        val bytes         = Payloads.last.getBytes(StandardCharsets.UTF_8)
        val list          = Chunk(Coding.Gzip, Coding.Deflate, Coding.Brotli, Coding.Zstd).filter(backend.supports)
        val encoded       = list.foldLeft(bytes) { (current, coding) =>
          val algo = coding match {
            case Coding.Gzip    => CompressionAlgorithm.Gzip()
            case Coding.Deflate => CompressionAlgorithm.Deflate()
            case Coding.Brotli  => CompressionAlgorithm.Brotli()
            case Coding.Zstd    => CompressionAlgorithm.Zstd()
          }
          encode(algo, current)
        }
        val parsed        =
          Compression.parseContentEncoding(Chunk(list.map(_.token).mkString(", ")), DecompressionConfig.default)
        val throughBytes  = parsed match {
          case Right(codings) => decodeBytes(codings, DecompressionConfig.default, 1L << 20, encoded)
          case Left(error)    => throw new AssertionError(error)
        }
        val throughStream = parsed match {
          case Right(codings) =>
            collect(
              Compression.decodeStream(
                codings,
                DecompressionConfig.default,
                1L << 20,
                streamOf(encoded),
                _ => new RuntimeException,
                d => new RuntimeException(d),
              ),
            )
          case Left(error)    => throw new AssertionError(error)
        }
        assertTrue(
          parsed == Right(list),
          throughBytes.sameElements(bytes),
          throughStream.sameElements(bytes),
        )
      },
      test("parses gzip header, payload, and trailer across one-byte feeds") {
        val bytes = Payloads.last.getBytes(StandardCharsets.UTF_8)
        val gz    = encode(CompressionAlgorithm.Gzip(), bytes)
        val stage = new DeflateFramingDecoderStage(new JdkDeflateDecoder, Coding.Gzip, JdkChecksumProvider)
        val out   = new ByteArrayOutputStream()
        val sink  = new ByteSink {
          def write(b: Array[Byte], off: Int, len: Int): Unit = out.write(b, off, len)
        }
        try {
          var i = 0
          while (i < gz.length) {
            stage.feed(gz, i, 1, sink)
            i += 1
          }
          stage.finish(sink)
          assertTrue(out.toByteArray.sameElements(bytes))
        } finally stage.close()
      },
      test("interoperates with java.util.zip in both directions") {
        val bytes = Payloads.last.getBytes(StandardCharsets.UTF_8)
        val gz    = encode(CompressionAlgorithm.Gzip(), bytes)
        val df    = encode(CompressionAlgorithm.Deflate(), bytes)
        val jdkGz = gzipJdk(bytes)
        val jdkDf = deflateJdk(bytes)
        val ourGz = decodeBytes(Chunk(Coding.Gzip), DecompressionConfig.default, 1L << 20, jdkGz)
        val ourDf = decodeBytes(Chunk(Coding.Deflate), DecompressionConfig.default, 1L << 20, jdkDf)
        assertTrue(
          gunzipJdk(gz).sameElements(bytes),
          inflateJdk(df).sameElements(bytes),
          ourGz.sameElements(bytes),
          ourDf.sameElements(bytes),
          collect(
            Compression.decodeStream(
              Chunk(Coding.Gzip),
              DecompressionConfig.default,
              1L << 20,
              streamOf(jdkGz),
              _ => new RuntimeException,
              d => new RuntimeException(d),
            ),
          ).sameElements(bytes),
        )
      },
      test("handles stacked codings in reverse order") {
        val bytes   = Payloads.last.getBytes(StandardCharsets.UTF_8)
        val first   = gzipJdk(bytes)
        val stacked = deflateJdk(first) // Content-Encoding: gzip, deflate
        val parsed  = Compression.parseContentEncoding(Chunk("gzip, deflate"), DecompressionConfig.default)
        val out     = parsed match {
          case Right(codings) => decodeBytes(codings, DecompressionConfig.default, 1L << 20, stacked)
          case Left(error)    => throw new AssertionError(error)
        }
        val tooDeep = Compression.parseContentEncoding(
          Chunk("gzip, deflate"),
          DecompressionConfig.default.copy(maxChainLength = 1),
        )
        assertTrue(
          parsed == Right(Chunk(Coding.Gzip, Coding.Deflate)),
          out.sameElements(bytes),
          tooDeep.isLeft,
        )
      },
      test("rejects trailing/truncated data, corrupt checksums, and enforces caps for every coding") {
        val bytes      = Payloads.last.getBytes(StandardCharsets.UTF_8)
        val algorithms = List(
          CompressionAlgorithm.Gzip(),
          CompressionAlgorithm.Deflate(),
          CompressionAlgorithm.Brotli(),
          CompressionAlgorithm.Zstd(),
        ).filter(a => backend.supports(a.coding))
        val results    = algorithms.map { algo =>
          val coded     = encode(algo, bytes)
          val trailing  = coded ++ Array[Byte](1, 2, 3)
          val truncated = coded.dropRight(1)
          val malformed = (input: Array[Byte]) =>
            thrown(decodeBytes(Chunk(algo.coding), DecompressionConfig.default, 1L << 20, input))
          val tooLarge  = thrown(
            decodeBytes(
              Chunk(algo.coding),
              DecompressionConfig.default.copy(maxDecompressedSize = 64L),
              64L,
              coded,
            ),
          )
          (
            algo.coding,
            malformed(trailing).exists(_.isInstanceOf[RequestBodyException]),
            malformed(truncated).exists(_.isInstanceOf[RequestBodyException]),
            tooLarge.exists(_.isInstanceOf[RequestBodyException.TooLarge]),
          )
        }
        val jdkAlgos   = algorithms.filter(a => a.coding == Coding.Gzip || a.coding == Coding.Deflate)
        val corruptOk  = jdkAlgos.forall { algo =>
          val coded   = encode(algo, bytes)
          val corrupt = coded.clone()
          corrupt(corrupt.length - 1) = (corrupt(corrupt.length - 1) ^ 0xff).toByte
          thrown(decodeBytes(Chunk(algo.coding), DecompressionConfig.default, 1L << 20, corrupt))
            .exists(_.isInstanceOf[RequestBodyException])
        }
        assertTrue(
          algorithms.nonEmpty,
          results.forall(_._2),
          results.forall(_._3),
          results.forall(_._4),
          corruptOk,
        )
      },
    ),
    suite("backend conformance")(
      test("JDK and native backends satisfy the same codec matrix") {
        val backends: Chunk[CompressionBackend] =
          Chunk[CompressionBackend](JdkBackend) ++
            (if (NativeBackend.available) Chunk[CompressionBackend](NativeBackend) else Chunk.empty)
        val algorithms                          = List(
          CompressionAlgorithm.Gzip(),
          CompressionAlgorithm.Deflate(level = 1),
          CompressionAlgorithm.Brotli(quality = 4),
          CompressionAlgorithm.Zstd(level = 3),
        )
        val results                             = for {
          b    <- backends
          algo <- algorithms if b.supports(algo.coding)
          text <- Payloads
        } yield {
          val bytes   = text.getBytes(StandardCharsets.UTF_8)
          val coded   = StreamCompression
            .encode(b, algo, streamOf(bytes))
            .runCollect
            .getOrElse(Chunk.empty)
            .toArray
          val decoded = StreamCompression
            .decode(
              b,
              Chunk(algo.coding),
              CompressionEngine.effectiveZstdWindowLog(DecompressionConfig.default),
              1L << 20,
              _ => new RuntimeException("too large"),
              d => new RuntimeException(d),
              streamOf(coded),
            )
            .runCollect
            .getOrElse(Chunk.empty)
            .toArray
          decoded.sameElements(bytes)
        }
        val jdkOnly = CompressionEngine.selectAlgorithm(JdkBackend, ResponseCompressionConfig.default, Chunk("br"))
        val jdkGzip = CompressionEngine.selectAlgorithm(JdkBackend, ResponseCompressionConfig.default, Chunk("gzip"))
        assertTrue(
          backends.exists(_ eq JdkBackend),
          results.forall(identity),
          jdkOnly.isEmpty,
          jdkGzip.map(_.coding) == Some(Coding.Gzip),
        )
      },
    ),
    suite("negotiation")(
      test("selects by q-value, server order, aliases and wildcard") {
        val config         = ResponseCompressionConfig.default
        val select         =
          (values: Chunk[String]) => CompressionEngine.selectAlgorithm(backend, config, values).map(_.coding)
        val wildcardWinner = if (backend.supports(Coding.Zstd)) Some(Coding.Zstd) else Some(Coding.Deflate)
        val brExpected     = if (backend.supports(Coding.Brotli)) Some(Coding.Brotli) else None
        assertTrue(
          select(Chunk("gzip, deflate")) == Some(Coding.Gzip),
          select(Chunk("deflate;q=0.9, gzip;q=0.8")) == Some(Coding.Deflate),
          select(Chunk("x-gzip;q=0.5, deflate;q=0.5")) == Some(Coding.Gzip),
          select(Chunk("gzip;q=0, *;q=0.5")) == wildcardWinner,
          select(Chunk("*;q=0")) == None,
          select(Chunk.empty) == None,
          select(Chunk("br")) == brExpected,
        )
      },
    ),
  ) @@ sequential
}
