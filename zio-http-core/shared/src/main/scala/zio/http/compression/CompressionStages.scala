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

import zio.http.Coding

/** A streaming container-framed byte transformer stage. */
private[http] trait EncoderStage {
  def feed(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit
  def finish(sink: ByteSink): Unit
  def close(): Unit
}

private[http] trait DecoderStage {
  def feed(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit
  def finish(sink: ByteSink): Unit
  def close(): Unit
}

private[http] final class SimpleEncoderStage(raw: RawEncoder) extends EncoderStage {
  def feed(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit =
    if (len > 0) raw.encode(input, off, len, sink)
  def finish(sink: ByteSink): Unit                                       = raw.finish(sink)
  def close(): Unit                                                      = raw.close()
}

private[http] final class SimpleDecoderStage(raw: RawDecoder) extends DecoderStage {
  private var finished = false

  def feed(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit =
    if (len > 0) {
      if (finished) throw new CompressionFormatException("Trailing data after compressed stream")
      val consumed = raw.decode(input, off, len, sink)
      if (raw.isFinished) {
        if (consumed != len) throw new CompressionFormatException("Trailing data after compressed stream")
        finished = true
      } else if (consumed != len) throw new CompressionFormatException("Compressed stream stalled")
    }

  def finish(sink: ByteSink): Unit =
    if (!finished) {
      raw.finish()
      if (!raw.isFinished) throw new CompressionFormatException("Truncated compressed stream")
      finished = true
    }

  def close(): Unit = raw.close()
}

/**
 * Encodes plaintext into a gzip or zlib (deflate) container over a raw DEFLATE
 * kernel. Framing and checksums live in the portable core so every backend
 * behaves identically.
 */
private[http] final class DeflateFramingEncoderStage(
  raw: RawEncoder,
  coding: Coding,
  checksums: ChecksumProvider,
) extends EncoderStage {
  private val gzip          = coding == Coding.Gzip
  private val checksum      = if (gzip) checksums.crc32() else checksums.adler32()
  private val trailer       = new Array[Byte](8)
  private var totalIn       = 0L
  private var headerWritten = false

  def feed(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit = {
    writeHeader(sink)
    if (len > 0) {
      checksum.update(input, off, len)
      totalIn += len.toLong
      raw.encode(input, off, len, sink)
    }
  }

  def finish(sink: ByteSink): Unit = {
    writeHeader(sink)
    raw.finish(sink)
    if (gzip) {
      writeIntLE(trailer, 0, checksum.value.toInt)
      writeIntLE(trailer, 4, totalIn.toInt)
      sink.write(trailer, 0, 8)
    } else {
      writeIntBE(trailer, 0, checksum.value.toInt)
      sink.write(trailer, 0, 4)
    }
  }

  def close(): Unit = raw.close()

  private def writeHeader(sink: ByteSink): Unit =
    if (!headerWritten) {
      headerWritten = true
      if (gzip) sink.write(DeflateFramingEncoderStage.GzipHeader, 0, 10)
      else sink.write(DeflateFramingEncoderStage.ZlibHeader, 0, 2)
    }

  private def writeIntLE(buf: Array[Byte], offset: Int, value: Int): Unit = {
    buf(offset) = (value & 0xff).toByte
    buf(offset + 1) = ((value >>> 8) & 0xff).toByte
    buf(offset + 2) = ((value >>> 16) & 0xff).toByte
    buf(offset + 3) = ((value >>> 24) & 0xff).toByte
  }

  private def writeIntBE(buf: Array[Byte], offset: Int, value: Int): Unit = {
    buf(offset) = ((value >>> 24) & 0xff).toByte
    buf(offset + 1) = ((value >>> 16) & 0xff).toByte
    buf(offset + 2) = ((value >>> 8) & 0xff).toByte
    buf(offset + 3) = (value & 0xff).toByte
  }
}

private[http] object DeflateFramingEncoderStage {
  private val GzipHeader: Array[Byte] =
    Array[Byte](0x1f, 0x8b.toByte, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff.toByte)
  private val ZlibHeader: Array[Byte] = Array[Byte](0x78, 0x9c.toByte)
}

private[http] final class DeflateFramingDecoderStage(
  raw: RawDecoder,
  coding: Coding,
  checksums: ChecksumProvider,
) extends DecoderStage {
  private val gzip            = coding == Coding.Gzip
  private val checksum        = if (gzip) checksums.crc32() else checksums.adler32()
  private val trailerLength   = if (gzip) 8 else 4
  private val trailer         = new Array[Byte](8)
  private var trailerLen      = 0
  private var totalOut        = 0L
  private var headerDone      = false
  private var payloadFinished = false
  private var finished        = false

  private var gzipPos        = 0
  private var gzipFlags      = 0
  private var extraLow       = 0
  private var extraRemaining = 0
  private var gzipState      = DeflateFramingDecoderStage.GzipFixed
  private var zlibPos        = 0
  private var zlibCmf        = 0

  private final class UpdatingSink extends ByteSink {
    var target: ByteSink                                    = null
    def write(bytes: Array[Byte], off: Int, len: Int): Unit =
      if (len > 0) {
        checksum.update(bytes, off, len)
        totalOut += len.toLong
        target.write(bytes, off, len)
      }
  }

  private val updatingSink = new UpdatingSink

  def feed(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit =
    if (len > 0) {
      if (finished) throw new CompressionFormatException("Trailing data after compressed stream")
      var pos = off
      val end = off + len
      if (!headerDone) {
        pos = parseHeader(input, pos, end)
        if (!headerDone) return
      }
      if (pos < end) {
        if (payloadFinished) collectTrailer(input, pos, end)
        else {
          val remaining = end - pos
          updatingSink.target = sink
          val consumed  = raw.decode(input, pos, remaining, updatingSink)
          if (raw.isFinished) {
            payloadFinished = true
            val next = pos + consumed
            if (next < end) collectTrailer(input, next, end)
          } else if (consumed != remaining) throw new CompressionFormatException("Compressed stream stalled")
        }
      }
    }

  def finish(sink: ByteSink): Unit =
    if (!finished) {
      if (!headerDone)
        throw new CompressionFormatException(if (gzip) "Truncated gzip header" else "Truncated deflate header")
      if (!payloadFinished) {
        if (raw.isFinished) payloadFinished = true
        else {
          raw.finish()
          if (!raw.isFinished) throw new CompressionFormatException("Truncated compressed stream")
          payloadFinished = true
        }
      }
      if (trailerLen < trailerLength)
        throw new CompressionFormatException(if (gzip) "Truncated gzip trailer" else "Truncated deflate trailer")
      validateTrailer()
      finished = true
    }

  def close(): Unit = raw.close()

  private def parseHeader(input: Array[Byte], start: Int, end: Int): Int =
    if (gzip) parseGzipHeader(input, start, end)
    else {
      var i = start
      while (i < end && !headerDone) {
        if (zlibPos == 0) zlibCmf = input(i) & 0xff
        else {
          val flg = input(i) & 0xff
          val cmf = zlibCmf
          if ((cmf & 0x0f) != 8) throw new CompressionFormatException("Unsupported deflate compression method")
          if ((cmf >>> 4) > 7) throw new CompressionFormatException("Invalid deflate window size")
          if ((flg & 0x20) != 0) throw new CompressionFormatException("Compressed stream requires a preset dictionary")
          if (((cmf << 8) | flg) % 31 != 0) throw new CompressionFormatException("Invalid deflate header checksum")
          headerDone = true
        }
        zlibPos += 1
        i += 1
      }
      i
    }

  private def parseGzipHeader(input: Array[Byte], start: Int, end: Int): Int = {
    var i = start
    while (i < end && !headerDone) {
      val b = input(i) & 0xff
      gzipState match {
        case DeflateFramingDecoderStage.GzipFixed      =>
          gzipPos match {
            case 0 => if (b != 0x1f) throw new CompressionFormatException("Invalid gzip header magic")
            case 1 => if (b != 0x8b) throw new CompressionFormatException("Invalid gzip header magic")
            case 2 => if (b != 0x08) throw new CompressionFormatException(s"Unsupported gzip compression method: $b")
            case 3 =>
              gzipFlags = b
              if ((b & 0xe0) != 0) throw new CompressionFormatException("Reserved gzip header flags are set")
            case _ => ()
          }
          gzipPos += 1
          if (gzipPos == 10) gzipState = afterFixedHeader()
        case DeflateFramingDecoderStage.GzipExtraLenLo =>
          extraLow = b
          gzipState = DeflateFramingDecoderStage.GzipExtraLenHi
        case DeflateFramingDecoderStage.GzipExtraLenHi =>
          extraRemaining = extraLow | (b << 8)
          gzipState = if (extraRemaining > 0) DeflateFramingDecoderStage.GzipExtra else afterExtra()
        case DeflateFramingDecoderStage.GzipExtra      =>
          extraRemaining -= 1
          if (extraRemaining == 0) gzipState = afterExtra()
        case DeflateFramingDecoderStage.GzipName       =>
          if (b == 0) gzipState = afterName()
        case DeflateFramingDecoderStage.GzipComment    =>
          if (b == 0) gzipState = afterComment()
        case DeflateFramingDecoderStage.GzipHeaderCrc1 => gzipState = DeflateFramingDecoderStage.GzipHeaderCrc2
        case DeflateFramingDecoderStage.GzipHeaderCrc2 =>
          headerDone = true
          gzipState = DeflateFramingDecoderStage.GzipDone
        case _                                         => ()
      }
      i += 1
    }
    i
  }

  private def afterFixedHeader(): Int =
    if ((gzipFlags & 0x04) != 0) DeflateFramingDecoderStage.GzipExtraLenLo else afterExtra()

  private def afterExtra(): Int =
    if ((gzipFlags & 0x08) != 0) DeflateFramingDecoderStage.GzipName else afterName()

  private def afterName(): Int =
    if ((gzipFlags & 0x10) != 0) DeflateFramingDecoderStage.GzipComment else afterComment()

  private def afterComment(): Int =
    if ((gzipFlags & 0x02) != 0) DeflateFramingDecoderStage.GzipHeaderCrc1
    else {
      headerDone = true
      DeflateFramingDecoderStage.GzipDone
    }

  private def collectTrailer(input: Array[Byte], start: Int, end: Int): Unit = {
    var pos = start
    while (pos < end && trailerLen < trailerLength) {
      trailer(trailerLen) = input(pos)
      trailerLen += 1
      pos += 1
    }
    if (trailerLen == trailerLength) {
      validateTrailer()
      finished = true
      if (pos < end) throw new CompressionFormatException("Trailing data after compressed stream")
    }
  }

  private def validateTrailer(): Unit =
    if (gzip) {
      val expectedCrc  = readIntLE(trailer, 0) & 0xffffffffL
      val expectedSize = readIntLE(trailer, 4) & 0xffffffffL
      if (expectedCrc != (checksum.value & 0xffffffffL))
        throw new CompressionFormatException("Gzip CRC mismatch")
      if (expectedSize != (totalOut & 0xffffffffL))
        throw new CompressionFormatException("Gzip size mismatch")
    } else {
      val expected = readIntBE(trailer, 0) & 0xffffffffL
      if (expected != (checksum.value & 0xffffffffL))
        throw new CompressionFormatException("Deflate checksum mismatch")
    }

  private def readIntLE(bytes: Array[Byte], offset: Int): Int =
    (bytes(offset) & 0xff) |
      ((bytes(offset + 1) & 0xff) << 8) |
      ((bytes(offset + 2) & 0xff) << 16) |
      ((bytes(offset + 3) & 0xff) << 24)

  private def readIntBE(bytes: Array[Byte], offset: Int): Int =
    ((bytes(offset) & 0xff) << 24) |
      ((bytes(offset + 1) & 0xff) << 16) |
      ((bytes(offset + 2) & 0xff) << 8) |
      (bytes(offset + 3) & 0xff)
}

private[http] object DeflateFramingDecoderStage {
  final val GzipFixed      = 0
  final val GzipExtraLenLo = 1
  final val GzipExtraLenHi = 2
  final val GzipExtra      = 3
  final val GzipName       = 4
  final val GzipComment    = 5
  final val GzipHeaderCrc1 = 6
  final val GzipHeaderCrc2 = 7
  final val GzipDone       = 8
}
