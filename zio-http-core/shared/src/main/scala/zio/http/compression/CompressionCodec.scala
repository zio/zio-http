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

import zio.http.{Coding, CompressionAlgorithm}

/**
 * Portable compression failure shape; backends throw this for corrupt input.
 */
private[http] final class CompressionFormatException(val detail: String) extends RuntimeException(detail)

private[http] trait ByteSink {
  def write(bytes: Array[Byte], off: Int, len: Int): Unit
}

private[http] trait Checksum {
  def update(bytes: Array[Byte], off: Int, len: Int): Unit
  def value: Long
}

private[http] trait ChecksumProvider {
  def crc32(): Checksum
  def adler32(): Checksum
}

/**
 * Raw streaming encoder. `encode` must consume the whole input slice and emit
 * all available output to `sink`; `finish` must flush the stream through its
 * complete trailer/end marker and return only when the codec reports done.
 */
private[http] trait RawEncoder {
  def encode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit
  def finish(sink: ByteSink): Unit
  def close(): Unit
}

/**
 * Raw streaming decoder. `decode` returns the number of input bytes consumed;
 * it may consume less than `len` only when `isFinished` becomes true (the
 * remaining bytes belong to a container trailer or are trailing data). Once
 * finished, later input is rejected by the framing stage.
 */
private[http] trait RawDecoder {
  def decode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Int
  def isFinished: Boolean
  def finish(): Unit
  def close(): Unit
}

private[http] trait CompressionBackend {
  def id: String
  def supports(coding: Coding): Boolean
  def newEncoder(algorithm: CompressionAlgorithm): RawEncoder
  def newDecoder(coding: Coding, zstdWindowLogMax: Int): RawDecoder
  def checksums: ChecksumProvider
}
