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

import java.util.zip.{Adler32, CRC32, DataFormatException, Deflater, Inflater}

import zio.http.{Coding, CompressionAlgorithm}

private[http] final class JdkDeflateEncoder(level: Int) extends RawEncoder {
  private var deflater = new Deflater(level, true)
  private val out      = new Array[Byte](CompressionEngine.OutputChunkSize)

  def encode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit =
    if (len > 0) {
      deflater.setInput(input, off, len)
      while (!deflater.needsInput()) {
        val n = deflater.deflate(out, 0, out.length, Deflater.NO_FLUSH)
        if (n > 0) sink.write(out, 0, n)
        else if (!deflater.needsInput() && !deflater.finished())
          throw new CompressionFormatException("Deflater made no progress")
      }
    }

  def finish(sink: ByteSink): Unit = {
    deflater.finish()
    while (!deflater.finished()) {
      val n = deflater.deflate(out, 0, out.length, Deflater.NO_FLUSH)
      if (n > 0) sink.write(out, 0, n)
      else if (!deflater.finished())
        throw new CompressionFormatException("Deflater made no progress while finishing")
    }
  }

  def close(): Unit = deflater.end()

  private[http] def reset(): Unit = {
    deflater.reset()
    deflater.setLevel(level)
  }
}

private[http] final class JdkDeflateDecoder extends RawDecoder {
  private var inflater = new Inflater(true)
  private val out      = new Array[Byte](CompressionEngine.OutputChunkSize)

  def decode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Int =
    if (len <= 0 || inflater.finished()) 0
    else {
      inflater.setInput(input, off, len)
      var continue = true
      while (continue && !inflater.finished()) {
        val n =
          try inflater.inflate(out)
          catch {
            case error: DataFormatException =>
              throw new CompressionFormatException(Option(error.getMessage).getOrElse("invalid compressed data"))
          }
        if (n > 0) sink.write(out, 0, n)
        else if (inflater.needsDictionary())
          throw new CompressionFormatException("Compressed stream requires a preset dictionary")
        else if (inflater.needsInput()) continue = false
        else if (inflater.finished()) continue = false
        else throw new CompressionFormatException("Compressed stream stalled")
      }
      if (inflater.finished()) len - inflater.getRemaining else len
    }

  def isFinished: Boolean = inflater.finished()

  def finish(): Unit =
    if (!inflater.finished()) throw new CompressionFormatException("Truncated compressed stream")

  def close(): Unit = inflater.end()

  private[http] def reset(): Unit = inflater.reset()
}

private[http] final class JdkCrc32 extends Checksum {
  private val crc                                          = new CRC32
  def update(bytes: Array[Byte], off: Int, len: Int): Unit = crc.update(bytes, off, len)
  def value: Long                                          = crc.getValue
}

private[http] final class JdkAdler32 extends Checksum {
  private val adler                                        = new Adler32
  def update(bytes: Array[Byte], off: Int, len: Int): Unit = adler.update(bytes, off, len)
  def value: Long                                          = adler.getValue
}

private[http] object JdkChecksumProvider extends ChecksumProvider {
  def crc32(): Checksum   = new JdkCrc32
  def adler32(): Checksum = new JdkAdler32
}

private[http] object JdkBackend extends CompressionBackend {
  val id: String = "jdk"

  def supports(coding: Coding): Boolean =
    coding == Coding.Gzip || coding == Coding.Deflate

  def newEncoder(algorithm: CompressionAlgorithm): RawEncoder =
    algorithm match {
      case CompressionAlgorithm.Gzip(level)    => new JdkDeflateEncoder(level)
      case CompressionAlgorithm.Deflate(level) => new JdkDeflateEncoder(level)
      case other                               =>
        throw new IllegalArgumentException(s"JDK backend does not support ${other.coding.token}")
    }

  def newDecoder(coding: Coding, zstdWindowLogMax: Int): RawDecoder =
    coding match {
      case Coding.Gzip | Coding.Deflate => new JdkDeflateDecoder
      case other                        =>
        throw new IllegalArgumentException(s"JDK backend does not support ${other.token}")
    }

  def checksums: ChecksumProvider = JdkChecksumProvider
}
