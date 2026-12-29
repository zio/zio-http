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
package zio.http.compression

import java.util.Locale

import scala.util.control.NonFatal

import zio.blocks.chunk.{Chunk, ChunkBuilder}
import zio.http.{Coding, CompressionAlgorithm, DecompressionConfig, ResponseCompressionConfig}

/** Reusable growing sink used by the streaming transform; reset per feed. */
private[http] final class ChunkAccumulatingSink(initialSize: Int) extends ByteSink {
  private var buffer = new Array[Byte](math.max(initialSize, 64))
  private var pos    = 0

  def begin(): Unit = pos = 0

  def write(bytes: Array[Byte], off: Int, len: Int): Unit =
    if (len > 0) {
      val required = pos + len
      if (required > buffer.length) {
        var next = buffer.length << 1
        while (next < required) next = Math.max(required.toLong, next.toLong << 1).toInt
        buffer = java.util.Arrays.copyOf(buffer, next)
      }
      System.arraycopy(bytes, off, buffer, pos, len)
      pos = required
    }

  def end(): Chunk[Byte] =
    if (pos == 0) Chunk.empty
    else Chunk.fromArray(java.util.Arrays.copyOf(buffer, pos))
}

/** Sink that grows a single array (buffered decode path), bounded by `cap`. */
private[http] final class GrowingByteSink(cap: Long, onTooLarge: Long => Throwable) extends ByteSink {
  private var buffer = new Array[Byte](math.min(math.max(cap, 1024L), 64L * 1024L).toInt)
  private var len    = 0

  def write(bytes: Array[Byte], off: Int, len0: Int): Unit =
    if (len0 > 0) {
      if (len.toLong > cap - len0.toLong) throw onTooLarge(cap)
      val required = len + len0
      if (required > buffer.length) {
        val doubled = math.max(required.toLong, buffer.length.toLong * 2L)
        val bounded = math.min(doubled, math.min(cap, Int.MaxValue.toLong))
        if (required.toLong > bounded)
          throw onTooLarge(cap)
        buffer = java.util.Arrays.copyOf(buffer, bounded.toInt)
      }
      System.arraycopy(bytes, off, buffer, len, len0)
      len = required
    }

  def toArray: Array[Byte] = java.util.Arrays.copyOf(buffer, len)
}

private[http] final class EncoderChain(stage: EncoderStage) extends AutoCloseable {
  private val sink = new ChunkAccumulatingSink(CompressionEngine.OutputChunkSize)

  def feed(input: Array[Byte]): Chunk[Byte] = {
    sink.begin()
    stage.feed(input, 0, input.length, sink)
    sink.end()
  }

  def finish(): Chunk[Byte] = {
    sink.begin()
    stage.finish(sink)
    sink.end()
  }

  def close(): Unit = stage.close()
}

private[http] final class DecoderChain(
  stages: Array[DecoderStage],
  finalSink: ByteSink,
  cap: Long,
  onTooLarge: Long => Throwable,
) extends AutoCloseable {
  private val stageSinks: Array[ByteSink] = new Array[ByteSink](stages.length)
  private var index                       = 0
  while (index < stages.length) {
    stageSinks(index) = new StageSink(index)
    index += 1
  }

  private final class StageSink(stageIndex: Int) extends ByteSink {
    private var total                                       = 0L
    def write(bytes: Array[Byte], off: Int, len: Int): Unit =
      if (len > 0) {
        if (total > cap - len.toLong) throw onTooLarge(cap)
        total += len.toLong
        if (stageIndex + 1 == stages.length) finalSink.write(bytes, off, len)
        else stages(stageIndex + 1).feed(bytes, off, len, stageSinks(stageIndex + 1))
      }
  }

  def feed(input: Array[Byte], off: Int, len: Int): Unit =
    if (len > 0) {
      if (stages.isEmpty) finalSink.write(input, off, len)
      else stages(0).feed(input, off, len, stageSinks(0))
    }

  def finish(): Unit = {
    var i = 0
    while (i < stages.length) {
      stages(i).finish(stageSinks(i))
      i += 1
    }
  }

  def close(): Unit = {
    var i                = 0
    var first: Throwable = null
    while (i < stages.length) {
      try stages(i).close()
      catch {
        case t: Throwable => if (first eq null) first = t
      }
      i += 1
    }
    if (first ne null) throw first
  }
}

private[http] object CompressionEngine {
  val InputChunkSize: Int  = 32 * 1024
  val OutputChunkSize: Int = 64 * 1024

  def availableAlgorithms(
    backend: CompressionBackend,
    config: ResponseCompressionConfig,
  ): Chunk[CompressionAlgorithm] =
    if (!config.enabled) Chunk.empty else config.algorithms.filter(a => backend.supports(a.coding))

  def availableCodings(backend: CompressionBackend, config: DecompressionConfig): Chunk[Coding] =
    if (!config.enabled) Chunk.empty else config.allowedCodings.filter(c => backend.supports(c))

  /**
   * Parses `Accept-Encoding` headers and returns the best configured, available
   * coding. Ties follow `config.algorithms` order; explicit entries (including
   * q=0) override the wildcard; `x-gzip` aliases `gzip`.
   */
  def selectAlgorithm(
    backend: CompressionBackend,
    config: ResponseCompressionConfig,
    acceptEncodingValues: Chunk[String],
  ): Option[CompressionAlgorithm] = {
    if (acceptEncodingValues.isEmpty) return None
    val explicit = scala.collection.mutable.HashMap.empty[String, Double]
    var wildcard = Double.NaN

    var vi     = 0
    val values = acceptEncodingValues
    while (vi < values.length) {
      val parts = values(vi).split(",", -1)
      var pi    = 0
      while (pi < parts.length) {
        val part = parts(pi).trim
        if (part.nonEmpty) {
          val pieces = part.split(";", -1)
          val token  = pieces(0).trim.toLowerCase(Locale.ROOT)
          if (token.nonEmpty) {
            var q  = 1.0
            var si = 1
            while (si < pieces.length) {
              val param = pieces(si).trim
              val eq    = param.indexOf('=')
              if (eq >= 0 && param.substring(0, eq).trim.equalsIgnoreCase("q")) {
                val rawQ = param.substring(eq + 1).trim
                try {
                  val parsed = rawQ.toDouble
                  if (!parsed.isNaN) q = math.max(0.0, math.min(1.0, parsed))
                } catch {
                  case _: NumberFormatException => ()
                }
              }
              si += 1
            }
            if (token == "*") {
              if (wildcard.isNaN) wildcard = q else wildcard = math.max(wildcard, q)
            } else {
              explicit.get(token) match {
                case Some(existing) => if (q > existing) explicit.update(token, q)
                case None           => explicit.update(token, q)
              }
            }
          }
        }
        pi += 1
      }
      vi += 1
    }

    def quality(coding: Coding): Double = {
      val token     = coding.token
      val explicitQ =
        if (coding == Coding.Gzip)
          explicit.get("gzip") match {
            case Some(q1) =>
              explicit.get("x-gzip") match {
                case Some(q2) => Some(math.max(q1, q2))
                case None     => Some(q1)
              }
            case None     => explicit.get("x-gzip")
          }
        else explicit.get(token)
      explicitQ.getOrElse(if (wildcard.isNaN) 0.0 else wildcard)
    }

    val algorithms = availableAlgorithms(backend, config)
    var best       = null.asInstanceOf[CompressionAlgorithm]
    var bestQ      = 0.0
    var i          = 0
    while (i < algorithms.length) {
      val algo = algorithms(i)
      val q    = quality(algo.coding)
      if (q > 0.0 && q > bestQ) {
        best = algo
        bestQ = q
      }
      i += 1
    }
    Option(best)
  }

  /**
   * Parses `Content-Encoding` into normalized codings in wire order (first
   * applied first). Unknown or disallowed tokens and over-long chains produce a
   * descriptive error.
   */
  def parseContentEncoding(
    rawValues: Chunk[String],
    config: DecompressionConfig,
    backend: CompressionBackend,
  ): Either[String, Chunk[Coding]] = {
    val tokens        = rawValues.flatMap(_.split(",", -1)).map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty)
    val result        = ChunkBuilder.make[Coding]()
    var count         = 0
    var error: String = null
    var i             = 0
    while (i < tokens.length && (error eq null)) {
      val token = tokens(i)
      if (token != "identity") {
        Coding.fromToken(token) match {
          case Some(coding) if config.allowedCodings.contains(coding) && backend.supports(coding) =>
            count += 1
            if (count > config.maxChainLength)
              error = s"Content-Encoding chain exceeds the maximum length of ${config.maxChainLength}"
            else result.addOne(coding)
          case _                                                                                  =>
            error = s"Unsupported Content-Encoding: $token"
        }
      }
      i += 1
    }
    if (error ne null) Left(error) else Right(result.result())
  }

  def effectiveZstdWindowLog(config: DecompressionConfig): Int =
    config.zstdWindowLogMax

  def encoderStage(backend: CompressionBackend, algorithm: CompressionAlgorithm): EncoderStage = {
    val raw = backend.newEncoder(algorithm)
    algorithm.coding match {
      case Coding.Gzip | Coding.Deflate =>
        new DeflateFramingEncoderStage(raw, algorithm.coding, backend.checksums)
      case _                            =>
        new SimpleEncoderStage(raw)
    }
  }

  def decoderStage(backend: CompressionBackend, coding: Coding, windowLogMax: Int): DecoderStage = {
    val raw = backend.newDecoder(coding, windowLogMax)
    coding match {
      case Coding.Gzip | Coding.Deflate =>
        new DeflateFramingDecoderStage(raw, coding, backend.checksums)
      case _                            =>
        new SimpleDecoderStage(raw)
    }
  }

  /**
   * Builds the decoder chain in reverse wire order, closing already-created
   * stages if a later stage fails to initialize.
   */
  def decoderStages(
    backend: CompressionBackend,
    wireCodings: Chunk[Coding],
    zstdWindowLogMax: Int,
  ): Array[DecoderStage] = {
    val reversed = wireCodings.reverse
    val stages   = new Array[DecoderStage](reversed.length)
    var i        = 0
    try {
      while (i < reversed.length) {
        stages(i) = decoderStage(backend, reversed(i), zstdWindowLogMax)
        i += 1
      }
      stages
    } catch {
      case t: Throwable =>
        var j = 0
        while (j < i) {
          try stages(j).close()
          catch { case NonFatal(_) => () }
          j += 1
        }
        throw t
    }
  }

  /** Buffered decode of a complete compressed payload. */
  def decodeBytes(
    backend: CompressionBackend,
    wireCodings: Chunk[Coding],
    zstdWindowLogMax: Int,
    cap: Long,
    input: Array[Byte],
    onTooLarge: Long => Throwable,
    onMalformed: String => Throwable,
  ): Array[Byte] =
    if (wireCodings.isEmpty) input
    else {
      val stages = decoderStages(backend, wireCodings, zstdWindowLogMax)
      val sink   = new GrowingByteSink(cap, onTooLarge)
      val chain  = new DecoderChain(stages, sink, cap, onTooLarge)
      try {
        chain.feed(input, 0, input.length)
        chain.finish()
        sink.toArray
      } catch {
        case e: CompressionFormatException => throw onMalformed(e.detail)
      } finally chain.close()
    }
}
