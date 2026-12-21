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
package zio.http.internal

import java.nio.charset.StandardCharsets

import scala.collection.mutable.ArrayBuffer

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe

import zio.http.{Boundary, Charset, ContentType, Headers, MultipartError, MultipartLimits, MultipartPart}

/**
 * Pure, incremental parser for `multipart/form-data` bodies.
 *
 * Feed it arbitrary chunks with [[feedChunk]] and call [[finish]] once the body
 * stream ends. Boundary lines may be split across any number of chunks,
 * including in the middle of the leading `CRLF`, the boundary value or its
 * trailing `CRLF`. Parsed parts and the first terminal error are emitted as
 * `Either` events in wire order; after an error the parser stops producing
 * events.
 */
private[http] final class MultipartParser(boundary: String, limits: MultipartLimits) {

  import MultipartParser._

  private var state: Int      = StatePreamble
  private var failed: Boolean = false
  private var done: Boolean   = false
  private var partCount: Int  = 0

  private val preambleBuf       = new ArrayBuffer[Byte](128)
  private val headerBuf         = new ArrayBuffer[Byte](256)
  private val bodyBuf           = new ArrayBuffer[Byte](1024)
  private var preambleScan: Int = 0
  private var headerScan: Int   = 0
  private var bodyScan: Int     = 0

  private val preambleDelim: Array[Byte] = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1)
  private val bodyDelim: Array[Byte]     = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1)
  private val events                     = new ArrayBuffer[Either[MultipartError, MultipartPart]](4)

  private var currentMeta: PartMeta = null

  /**
   * Feeds one arbitrary chunk of body bytes and returns any newly emitted
   * events.
   */
  def feedChunk(chunk: Chunk[Byte]): Chunk[Either[MultipartError, MultipartPart]] = {
    if (!failed && !done && chunk.nonEmpty) {
      state match {
        case StatePreamble =>
          var i = 0
          while (i < chunk.length) { preambleBuf += chunk(i); i += 1 }
          advance()
        case StateHeaders  =>
          var i = 0
          while (i < chunk.length) { headerBuf += chunk(i); i += 1 }
          advance()
        case StateBody     =>
          var i = 0
          while (i < chunk.length) { bodyBuf += chunk(i); i += 1 }
          advance()
        case _             => ()
      }
    }
    drainEvents()
  }

  /** Signals the end of the body and returns any terminal events. */
  def finish(): Chunk[Either[MultipartError, MultipartPart]] = {
    if (!failed && !done) {
      state match {
        case StatePreamble =>
          fail(MultipartError.Malformed("body does not contain the boundary delimiter"))
        case StateHeaders  =>
          fail(MultipartError.Incomplete("body ended inside part headers"))
        case StateBody     =>
          fail(MultipartError.Incomplete("body ended before the closing boundary"))
        case _             => ()
      }
    }
    drainEvents()
  }

  private def fail(error: MultipartError): Unit = {
    if (!failed) {
      failed = true
      events += Left(error)
    }
  }

  private def drainEvents(): Chunk[Either[MultipartError, MultipartPart]] = {
    if (events.isEmpty) Chunk.empty
    else {
      val out = Chunk.fromArray(events.toArray[Either[MultipartError, MultipartPart]])
      events.clear()
      out
    }
  }

  private def advance(): Unit = {
    var running = true
    while (running && !failed && !done) {
      state match {
        case StatePreamble =>
          findDelimiter(preambleBuf, preambleDelim, preambleScan, requireLineStart = true) match {
            case DelimFound(position, end, closing) =>
              if (position.toLong > limits.maxPreambleBytes.toLong) {
                fail(
                  MultipartError.ExceededLimits(
                    "preamble",
                    position.toLong,
                    limits.maxPreambleBytes.toLong,
                  ),
                )
                running = false
              } else if (closing) {
                done = true
                preambleBuf.clear()
                preambleScan = 0
                running = false
              } else {
                val leftover = copySliceBuf(preambleBuf, end, preambleBuf.length)
                preambleBuf.clear()
                preambleScan = 0
                headerBuf.clear()
                headerBuf ++= leftover
                headerScan = 0
                state = StateHeaders
              }
            case DelimNeedMore(pos)                 =>
              if (pos.toLong > limits.maxPreambleBytes.toLong) {
                fail(
                  MultipartError.ExceededLimits(
                    "preamble",
                    pos.toLong,
                    limits.maxPreambleBytes.toLong,
                  ),
                )
                running = false
              } else {
                preambleScan = pos
                running = false
              }
            case DelimNotFound                      =>
              if (preambleBuf.length.toLong > limits.maxPreambleBytes.toLong) {
                fail(
                  MultipartError.ExceededLimits(
                    "preamble",
                    preambleBuf.length.toLong,
                    limits.maxPreambleBytes.toLong,
                  ),
                )
                running = false
              } else {
                preambleScan = math.max(0, preambleBuf.length - preambleDelim.length + 1)
                running = false
              }
          }

        case StateHeaders =>
          val terminator = findHeaderTerminator(headerBuf, headerScan)
          if (terminator >= 0) {
            val headerLen = terminator + 4
            if (headerLen > limits.maxPartHeaderBytes) {
              fail(MultipartError.ExceededLimits("part-headers", headerLen.toLong, limits.maxPartHeaderBytes.toLong))
              running = false
            } else {
              val headerBytes = copySliceArray(headerBuf, 0, terminator)
              val leftover    = copySliceBuf(headerBuf, headerLen, headerBuf.length)
              headerBuf.clear()
              headerScan = 0
              parseHeaders(headerBytes) match {
                case Left(error) =>
                  fail(error)
                  running = false
                case Right(meta) =>
                  if (partCount.toLong >= limits.maxParts.toLong) {
                    fail(MultipartError.ExceededLimits("parts", partCount.toLong + 1L, limits.maxParts.toLong))
                    running = false
                  } else {
                    partCount += 1
                    currentMeta = meta
                    bodyBuf.clear()
                    bodyBuf ++= leftover
                    bodyScan = 0
                    state = StateBody
                  }
              }
            }
          } else {
            if (headerBuf.length > limits.maxPartHeaderBytes) {
              fail(
                MultipartError.ExceededLimits(
                  "part-headers",
                  headerBuf.length.toLong,
                  limits.maxPartHeaderBytes.toLong,
                ),
              )
              running = false
            } else {
              headerScan = math.max(0, headerBuf.length - 3)
              running = false
            }
          }

        case StateBody =>
          findDelimiter(bodyBuf, bodyDelim, bodyScan, requireLineStart = false) match {
            case DelimFound(pos, end, closing) =>
              if (pos.toLong > limits.maxPartSizeBytes) {
                fail(MultipartError.ExceededLimits("part-size", pos.toLong, limits.maxPartSizeBytes))
                running = false
              } else {
                val bodyBytes = copySliceArray(bodyBuf, 0, pos)
                val leftover  = copySliceBuf(bodyBuf, end, bodyBuf.length)
                bodyBuf.clear()
                bodyScan = 0
                events += Right(buildPart(currentMeta, bodyBytes))
                currentMeta = null
                if (closing) {
                  done = true
                  running = false
                } else {
                  headerBuf.clear()
                  headerBuf ++= leftover
                  headerScan = 0
                  state = StateHeaders
                }
              }
            case DelimNeedMore(pos)            =>
              bodyScan = pos
              running = false
            case DelimNotFound                 =>
              val maxBuffered = limits.maxPartSizeBytes + bodyDelim.length.toLong + 4L
              if (bodyBuf.length.toLong > maxBuffered) {
                fail(MultipartError.ExceededLimits("part-size", bodyBuf.length.toLong, limits.maxPartSizeBytes))
                running = false
              } else {
                bodyScan = math.max(0, bodyBuf.length - bodyDelim.length + 1)
                running = false
              }
          }

        case _ =>
          running = false
      }
    }
  }

  private def buildPart(meta: PartMeta, bytes: Array[Byte]): MultipartPart = {
    if (meta.isSimple) {
      MultipartPart.Simple(
        meta.name,
        new String(bytes, Charset.UTF8.name),
        meta.headers,
      )
    } else if (meta.isBinary) {
      MultipartPart.Binary(
        meta.name,
        Chunk.fromArray(bytes),
        meta.contentType,
        meta.filename,
        meta.headers,
      )
    } else {
      val charset = meta.contentType.charset.getOrElse(Charset.UTF8)
      MultipartPart.Text(
        meta.name,
        new String(bytes, charset.name),
        meta.contentType,
        meta.filename,
        meta.headers,
      )
    }
  }
}

private[http] object MultipartParser {

  private val StatePreamble = 0
  private val StateHeaders  = 1
  private val StateBody     = 2

  private val Cr: Byte    = '\r'.toByte
  private val Lf: Byte    = '\n'.toByte
  private val Dash: Byte  = '-'.toByte
  private val Space: Byte = ' '.toByte
  private val Tab: Byte   = '\t'.toByte

  private final case class PartMeta(
    name: String,
    filename: Maybe[String],
    contentType: ContentType,
    headers: Headers,
    isBinary: Boolean,
    isSimple: Boolean,
  )

  private sealed trait DelimResult
  private final case class DelimFound(position: Int, end: Int, closing: Boolean) extends DelimResult
  private final case class DelimNeedMore(position: Int)                          extends DelimResult
  private case object DelimNotFound                                              extends DelimResult

  private sealed trait SuffixResult
  private final case class SuffixFound(end: Int, closing: Boolean) extends SuffixResult
  private case object SuffixNeedMore                               extends SuffixResult
  private case object SuffixInvalid                                extends SuffixResult

  /**
   * Validates the boundary carried by a `Content-Type` header and returns its
   * raw value with any surrounding quotes removed and quoted-pairs unescaped.
   * Content type parsing in blocks keeps boundary quotes as given, so decoding
   * normalizes them here before matching delimiter lines.
   */
  def normalizeBoundary(boundary: Boundary): Either[MultipartError, String] = {
    val raw   = boundary.value
    val value =
      if (raw.length >= 2 && raw.charAt(0) == '"' && raw.charAt(raw.length - 1) == '"')
        unescapeQuoted(raw.substring(1, raw.length - 1))
      else raw
    if (value.isEmpty) Left(MultipartError.Malformed("boundary is empty"))
    else if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)
      Left(MultipartError.Malformed("boundary contains CR or LF"))
    else Right(value)
  }

  private def unescapeQuoted(value: String): String = {
    val sb = new StringBuilder(value.length)
    var i  = 0
    while (i < value.length) {
      val c = value.charAt(i)
      if (c == '\\' && i + 1 < value.length) {
        sb.append(value.charAt(i + 1))
        i += 2
      } else {
        sb.append(c)
        i += 1
      }
    }
    sb.toString
  }

  private def copySliceBuf(buf: ArrayBuffer[Byte], from: Int, until: Int): ArrayBuffer[Byte] = {
    val out = new ArrayBuffer[Byte](math.max(0, until - from))
    var i   = math.max(0, from)
    val end = math.min(buf.length, until)
    while (i < end) {
      out += buf(i)
      i += 1
    }
    out
  }

  private def copySliceArray(buf: ArrayBuffer[Byte], from: Int, until: Int): Array[Byte] = {
    val start = math.max(0, from)
    val end   = math.min(buf.length, until)
    val len   = math.max(0, end - start)
    val out   = new Array[Byte](len)
    var i     = 0
    while (i < len) {
      out(i) = buf(start + i)
      i += 1
    }
    out
  }

  private def checkSuffix(buf: ArrayBuffer[Byte], start: Int): SuffixResult = {
    val n = buf.length
    if (start >= n) SuffixNeedMore
    else {
      val b0 = buf(start)
      if (b0 == Dash) {
        if (start + 1 >= n) SuffixNeedMore
        else if (buf(start + 1) == Dash) SuffixFound(start + 2, closing = true)
        else SuffixInvalid
      } else if (b0 == Cr) {
        if (start + 1 >= n) SuffixNeedMore
        else if (buf(start + 1) == Lf) SuffixFound(start + 2, closing = false)
        else SuffixInvalid
      } else if (b0 == Space || b0 == Tab) {
        var j = start
        while (j < n && (buf(j) == Space || buf(j) == Tab)) j += 1
        if (j >= n) SuffixNeedMore
        else if (buf(j) == Cr) {
          if (j + 1 >= n) SuffixNeedMore
          else if (buf(j + 1) == Lf) SuffixFound(j + 2, closing = false)
          else SuffixInvalid
        } else if (buf(j) == Dash) {
          if (j + 1 >= n) SuffixNeedMore
          else if (buf(j + 1) == Dash) SuffixFound(j + 2, closing = true)
          else SuffixInvalid
        } else SuffixInvalid
      } else SuffixInvalid
    }
  }

  private def findDelimiter(
    buf: ArrayBuffer[Byte],
    pattern: Array[Byte],
    from: Int,
    requireLineStart: Boolean,
  ): DelimResult = {
    val n                   = buf.length
    val m                   = pattern.length
    val maxStart            = n - m
    var pos                 = math.max(0, from)
    var result: DelimResult = null
    while (result == null && pos <= maxStart) {
      var k = 0
      while (k < m && buf(pos + k) == pattern(k)) k += 1
      if (k == m) {
        val lineOk =
          !requireLineStart || pos == 0 || (pos >= 2 && buf(pos - 2) == Cr && buf(pos - 1) == Lf)
        if (!lineOk) pos += 1
        else {
          checkSuffix(buf, pos + m) match {
            case SuffixFound(end, closing) => result = DelimFound(pos, end, closing)
            case SuffixNeedMore            => result = DelimNeedMore(pos)
            case SuffixInvalid             => pos += 1
          }
        }
      } else pos += 1
    }
    if (result == null) DelimNotFound else result
  }

  private def findHeaderTerminator(buf: ArrayBuffer[Byte], from: Int): Int = {
    val n   = buf.length
    var pos = math.max(0, from)
    var end = -1
    while (end < 0 && pos + 3 < n) {
      if (
        buf(pos) == Cr && buf(pos + 1) == Lf &&
        buf(pos + 2) == Cr && buf(pos + 3) == Lf
      ) end = pos
      else pos += 1
    }
    end
  }

  private def parseHeaders(headerBytes: Array[Byte]): Either[MultipartError, PartMeta] = {
    val text     = new String(headerBytes, StandardCharsets.UTF_8)
    val rawLines =
      if (text.isEmpty) Array.empty[String]
      else text.split("\r\n", -1)

    var headers                   = Headers.empty
    var disposition: String       = null
    var contentTypeHeader: String = null
    var i                         = 0
    var error: MultipartError     = null
    while (error == null && i < rawLines.length) {
      val line = rawLines(i)
      if (line.isEmpty) {
        error = MultipartError.InvalidPartHeader("empty header line")
      } else {
        val colon = line.indexOf(':')
        if (colon <= 0) {
          error = MultipartError.InvalidPartHeader("malformed header line: " + line)
        } else {
          val name  = line.substring(0, colon)
          val value = line.substring(colon + 1).trim
          Headers.validateName(name) match {
            case Left(err) =>
              error = MultipartError.InvalidPartHeader(err)
            case Right(_)  =>
              Headers.validateValue(value) match {
                case Left(err) =>
                  error = MultipartError.InvalidPartHeader(err)
                case Right(_)  =>
                  headers = headers.add(name, value)
                  if (name.equalsIgnoreCase("content-disposition")) disposition = value
                  else if (name.equalsIgnoreCase("content-type")) contentTypeHeader = value
              }
          }
        }
      }
      i += 1
    }

    if (error != null) Left(error)
    else if (disposition == null) Left(MultipartError.InvalidPartHeader("missing Content-Disposition header"))
    else {
      parseContentDisposition(disposition) match {
        case Left(err)               => Left(err)
        case Right((name, filename)) =>
          val (contentType, ctError) = contentTypeHeader match {
            case null => (defaultContentType(filename), null)
            case raw  =>
              ContentType.parse(raw) match {
                case Right(ct) => (ct, null)
                case Left(err) =>
                  (
                    ContentType.`application/octet-stream`,
                    MultipartError.InvalidPartHeader("invalid Content-Type: " + err),
                  )
              }
          }
          if (ctError != null) Left(ctError)
          else {
            val isBinary = contentType.mediaType.binary
            val isSimple = contentTypeHeader == null && filename.isAbsent
            Right(PartMeta(name, filename, contentType, headers, isBinary, isSimple))
          }
      }
    }
  }

  private def defaultContentType(filename: Maybe[String]): ContentType =
    if (filename.isDefined) ContentType.`application/octet-stream` else ContentType.`text/plain`

  private def parseContentDisposition(value: String): Either[MultipartError, (String, Maybe[String])] = {
    val n               = value.length
    var i               = 0
    while (i < n && (value.charAt(i) == ' ' || value.charAt(i) == '\t')) i += 1
    val start           = i
    while (i < n && value.charAt(i) != ';') i += 1
    val dispositionType = value.substring(start, i).trim
    if (!dispositionType.equalsIgnoreCase("form-data"))
      Left(MultipartError.InvalidPartHeader("Content-Disposition must be form-data"))
    else {
      var name: String            = null
      var filename: Maybe[String] = Maybe.absent
      var error: MultipartError   = null
      while (error == null && i < n) {
        while (i < n && (value.charAt(i) == ';' || value.charAt(i) == ' ' || value.charAt(i) == '\t')) i += 1
        if (i < n) {
          val keyStart = i
          while (i < n && value.charAt(i) != '=' && value.charAt(i) != ';') i += 1
          val key      = value.substring(keyStart, i).trim.toLowerCase
          if (i < n && value.charAt(i) == '=') {
            i += 1
            while (i < n && (value.charAt(i) == ' ' || value.charAt(i) == '\t')) i += 1
            if (i < n && value.charAt(i) == '"') {
              i += 1
              val sb   = new StringBuilder
              var done = false
              while (i < n && !done) {
                val c = value.charAt(i)
                if (c == '\\' && i + 1 < n) {
                  sb.append(value.charAt(i + 1))
                  i += 2
                } else if (c == '"') {
                  i += 1
                  done = true
                } else {
                  sb.append(c)
                  i += 1
                }
              }
              if (!done) {
                error = MultipartError.InvalidPartHeader("unterminated quoted parameter in Content-Disposition")
              } else {
                while (i < n && value.charAt(i) != ';') i += 1
                val paramValue = sb.toString
                if (key == "name") name = paramValue
                else if (key == "filename") filename = Maybe.present(paramValue)
              }
            } else {
              val valueStart = i
              while (i < n && value.charAt(i) != ';') i += 1
              val paramValue = value.substring(valueStart, i).trim
              if (key == "name") name = paramValue
              else if (key == "filename") filename = Maybe.present(paramValue)
            }
          }
        }
      }
      if (error != null) Left(error)
      else if (name == null) Left(MultipartError.InvalidPartHeader("Content-Disposition missing name parameter"))
      else Right((name, filename))
    }
  }
}
