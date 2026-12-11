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

package zio.http.h1bench

import java.nio.charset.StandardCharsets

import zio.blocks.chunk.Chunk
import zio.http.h1.{H1BodyFraming, H1Error, H1Framing, H1Header, H1Headers, H1Limits}

/**
 * Slice-backed header section of an HTTP/1.1 request head, retained as one
 * `Array[Byte]` plus parallel offset/length arrays.
 *
 * This is a benchmark-local port of the verified slice decoder. It lives in the
 * benchmark module (package `zio.http.h1bench`) so it can be measured without
 * touching production modules; the production `H1Validation` helpers are
 * `private[h1]`, so the handful of byte-level predicates needed here are
 * duplicated locally and deliberately mirror the merged decoder's checks.
 */
final class H1SliceHeaders private[h1bench] (
  private[h1bench] val bytes: Array[Byte],
  private[h1bench] val nameOffsets: Array[Int],
  private[h1bench] val nameLengths: Array[Int],
  private[h1bench] val valueOffsets: Array[Int],
  private[h1bench] val valueLengths: Array[Int],
) {
  def size: Int = nameOffsets.length

  def isEmpty: Boolean = nameOffsets.isEmpty

  def contains(name: String): Boolean = {
    var i     = 0
    var found = false
    while (!found && i < nameOffsets.length) {
      found = asciiEqualsIgnoreCase(nameOffsets(i), nameLengths(i), name)
      i += 1
    }
    found
  }

  /** Only matching values are materialised as `String`s. */
  def headerValues(name: String): List[String] = {
    val builder = List.newBuilder[String]
    var i       = 0
    while (i < nameOffsets.length) {
      if (asciiEqualsIgnoreCase(nameOffsets(i), nameLengths(i), name)) builder += valueAt(i)
      i += 1
    }
    builder.result()
  }

  /** Materialises the whole section as `(name, value)` pairs (Latin-1). */
  def toList: List[H1Header] = {
    val builder = List.newBuilder[H1Header]
    var i       = 0
    while (i < nameOffsets.length) {
      builder += H1Header(nameAt(i), valueAt(i))
      i += 1
    }
    builder.result()
  }

  /**
   * Only the fields `H1Framing` inspects; everything else stays unmaterialised.
   */
  private[h1bench] def framingView: List[H1Header] = {
    val builder = List.newBuilder[H1Header]
    var i       = 0
    while (i < nameOffsets.length) {
      if (
        asciiEqualsIgnoreCase(nameOffsets(i), nameLengths(i), "Content-Length") ||
        asciiEqualsIgnoreCase(nameOffsets(i), nameLengths(i), "Transfer-Encoding") ||
        asciiEqualsIgnoreCase(nameOffsets(i), nameLengths(i), "Trailer")
      ) builder += H1Header(nameAt(i), valueAt(i))
      i += 1
    }
    builder.result()
  }

  private def nameAt(i: Int): String =
    new String(bytes, nameOffsets(i), nameLengths(i), StandardCharsets.ISO_8859_1)

  private def valueAt(i: Int): String =
    new String(bytes, valueOffsets(i), valueLengths(i), StandardCharsets.ISO_8859_1)

  private def asciiEqualsIgnoreCase(off: Int, len: Int, name: String): Boolean = {
    if (len != name.length) return false
    var i = 0
    while (i < len) {
      val b = bytes(off + i) & 0xff
      val c = name.charAt(i).toInt
      if (foldAscii(b) != foldAscii(c)) return false
      i += 1
    }
    true
  }

  private def foldAscii(value: Int): Int =
    if (value >= 'A' && value <= 'Z') value + ('a' - 'A') else value
}

/** Request head decoded into slice-backed headers. */
final case class H1SliceRequest(
  method: String,
  target: String,
  headers: H1SliceHeaders,
  framing: H1BodyFraming,
)

/**
 * Single-shot HTTP/1.1 request-head decoder that retains the header section as
 * one copied `Array[Byte]` and exposes fields as offsets, mirroring the merged
 * `H1Decoder`'s validation while avoiding per-field `String` materialisation.
 */
final class H1SliceDecoder(val limits: H1Limits = H1Limits.Default) {
  private val CR: Byte = 13
  private val LF: Byte = 10

  def decode(bytes: Chunk[Byte]): Either[H1Error, H1SliceRequest] = {
    var pos = 0
    if (bytes.length >= 2 && bytes(0) == CR && bytes(1) == LF) pos = 2
    readLine(bytes, pos) match {
      case Left(error)       => Left(error)
      case Right(None)       => Left(incomplete)
      case Right(Some(line)) =>
        parseRequestLine(latin1(bytes, line._1, line._2)) match {
          case Left(error)             => Left(error)
          case Right((method, target)) =>
            parseHeaderSection(bytes, line._3) match {
              case Left(error)    => Left(error)
              case Right(headers) =>
                if (!headers.contains("Host"))
                  Left(H1Error.InvalidMessage("HTTP/1.1 request requires a Host header"))
                else
                  H1Framing.resolve(
                    H1Headers(headers.framingView),
                    limits,
                    isResponse = false,
                    statusCode = 0,
                    requestMethod = method,
                  ) match {
                    case Left(error)    => Left(error)
                    case Right(framing) => Right(H1SliceRequest(method, target, headers, framing))
                  }
            }
        }
    }
  }

  private def incomplete: H1Error = H1Error.InvalidMessage("incomplete request head")

  /**
   * `(contentStart, contentEnd, next)` where `contentEnd` is the index of the
   * CR.
   */
  private def readLine(bytes: Chunk[Byte], pos: Int): Either[H1Error, Option[(Int, Int, Int)]] = {
    var lf = pos
    while (lf < bytes.length && bytes(lf) != LF) lf += 1
    if (lf >= bytes.length) Right(None)
    else if (lf == pos || bytes(lf - 1) != CR) Left(H1Error.InvalidMessage("line must end with CRLF"))
    else {
      var i = pos
      while (i < lf - 1) {
        if (bytes(i) == CR) return Left(H1Error.InvalidMessage("lone CR inside a line"))
        i += 1
      }
      Right(Some((pos, lf - 1, lf + 1)))
    }
  }

  private def parseRequestLine(content: String): Either[H1Error, (String, String)] = {
    val first  = content.indexOf(' ')
    val second = if (first < 0) -1 else content.indexOf(' ', first + 1)
    if (first <= 0 || second <= first + 1 || second == content.length - 1 || content.indexOf(' ', second + 1) >= 0)
      Left(H1Error.InvalidMessage("invalid request line: '" + content + "'"))
    else {
      val method  = content.substring(0, first)
      val target  = content.substring(first + 1, second)
      val version = content.substring(second + 1)
      if (content.length > limits.maxRequestLineLength) Left(H1Error.LineTooLong("request line exceeds the bound"))
      else if (!H1SliceValidation.isToken(method)) Left(H1Error.InvalidMessage("invalid method: '" + method + "'"))
      else if (!H1SliceValidation.isValidTarget(target))
        Left(H1Error.InvalidMessage("invalid target: '" + target + "'"))
      else if (version != "HTTP/1.1") Left(H1Error.InvalidMessage("unsupported version: '" + version + "'"))
      else Right((method, target))
    }
  }

  /**
   * Validates every field line in order (first error identical to `H1Decoder`),
   * then copies the header section out of the feed exactly once and rewrites
   * field offsets relative to that retained array.
   */
  private def parseHeaderSection(bytes: Chunk[Byte], from: Int): Either[H1Error, H1SliceHeaders] = {
    var nameOffs     = new Array[Int](8)
    var nameLens     = new Array[Int](8)
    var valueOffs    = new Array[Int](8)
    var valueLens    = new Array[Int](8)
    var count        = 0
    var sectionBytes = 0
    var cursor       = from
    var headerEnd    = -1
    var done         = false
    while (!done) {
      readLine(bytes, cursor) match {
        case Left(error)                  => return Left(error)
        case Right(None)                  => return Left(incomplete)
        case Right(Some((start, e, nxt))) =>
          if (start == e) {
            done = true
            headerEnd = nxt
          } else {
            parseHeaderField(bytes, start, e, from) match {
              case Left(error)                     => return Left(error)
              case Right((nOff, nLen, vOff, vLen)) =>
                sectionBytes += (e - start + 2)
                count += 1
                if (nLen > limits.maxHeaderNameLength)
                  return Left(
                    H1Error.HeaderNameTooLong(
                      "header name exceeds the bound: '" + latin1(bytes, from + nOff, from + nOff + nLen) + "'",
                    ),
                  )
                else if (vLen > limits.maxHeaderValueLength)
                  return Left(H1Error.HeaderValueTooLong("header value exceeds the bound"))
                else if (sectionBytes > limits.maxHeaderSectionBytes)
                  return Left(H1Error.HeaderSectionTooLarge("header section exceeds the bound"))
                else if (count > limits.maxHeaderCount)
                  return Left(H1Error.TooManyHeaders("too many header fields"))
                else {
                  if (count > nameOffs.length) {
                    val grown = nameOffs.length * 2
                    nameOffs = java.util.Arrays.copyOf(nameOffs, grown)
                    nameLens = java.util.Arrays.copyOf(nameLens, grown)
                    valueOffs = java.util.Arrays.copyOf(valueOffs, grown)
                    valueLens = java.util.Arrays.copyOf(valueLens, grown)
                  }
                  nameOffs(count - 1) = nOff
                  nameLens(count - 1) = nLen
                  valueOffs(count - 1) = vOff
                  valueLens(count - 1) = vLen
                  cursor = nxt
                }
            }
          }
      }
    }
    val retained     = new Array[Byte](headerEnd - from)
    var i            = 0
    while (i < retained.length) {
      retained(i) = bytes(from + i)
      i += 1
    }
    Right(
      new H1SliceHeaders(
        retained,
        java.util.Arrays.copyOf(nameOffs, count),
        java.util.Arrays.copyOf(nameLens, count),
        java.util.Arrays.copyOf(valueOffs, count),
        java.util.Arrays.copyOf(valueLens, count),
      ),
    )
  }

  /**
   * `(nameOff, nameLen, valueOff, valueLen)` relative to `base`, OWS-trimmed
   * value.
   */
  private def parseHeaderField(
    bytes: Chunk[Byte],
    start: Int,
    end: Int,
    base: Int,
  ): Either[H1Error, (Int, Int, Int, Int)] = {
    val first      = bytes(start) & 0xff
    if (first == ' ' || first == '\t')
      return Left(H1Error.InvalidMessage("obs-fold continuation is forbidden"))
    var colon      = start
    while (colon < end && bytes(colon) != ':') colon += 1
    if (colon >= end || colon == start) return Left(H1Error.InvalidMessage("header field without a colon"))
    val before     = bytes(colon - 1) & 0xff
    if (before == ' ' || before == '\t')
      return Left(H1Error.InvalidMessage("whitespace before the header colon"))
    var i          = start
    while (i < colon) {
      if (!H1SliceValidation.isTokenChar((bytes(i) & 0xff).toChar))
        return Left(H1Error.InvalidMessage("invalid header name: '" + latin1(bytes, start, colon) + "'"))
      i += 1
    }
    var valueStart = colon + 1
    var valueEnd   = end
    while (valueStart < valueEnd && isOWS(bytes(valueStart))) valueStart += 1
    while (valueEnd > valueStart && isOWS(bytes(valueEnd - 1))) valueEnd -= 1
    i = valueStart
    while (i < valueEnd) {
      if (!H1SliceValidation.isHeaderValueByte(bytes(i) & 0xff))
        return Left(H1Error.InvalidMessage("invalid header value"))
      i += 1
    }
    Right((start - base, colon - start, valueStart - base, valueEnd - valueStart))
  }

  private def isOWS(b: Byte): Boolean = {
    val value = b & 0xff
    value == ' ' || value == '\t'
  }

  private def latin1(bytes: Chunk[Byte], from: Int, until: Int): String = {
    val chars = new Array[Char](until - from)
    var i     = 0
    while (from + i < until) {
      chars(i) = (bytes(from + i) & 0xff).toChar
      i += 1
    }
    new String(chars)
  }
}

/**
 * Byte-level predicates mirroring the merged codec's `private[h1]` validation.
 */
private[h1bench] object H1SliceValidation {
  def isToken(s: String): Boolean = {
    var i = 0
    if (s.isEmpty) return false
    while (i < s.length) {
      if (!isTokenChar(s.charAt(i))) return false
      i += 1
    }
    true
  }

  def isTokenChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') ||
      (c >= 'A' && c <= 'Z') ||
      (c >= '0' && c <= '9') ||
      (c == '!') || (c == '#') || (c == '$') || (c == '%') || (c == '&') ||
      (c == '\'') || (c == '*') || (c == '+') || (c == '-') || (c == '.') ||
      (c == '^') || (c == '_') || (c == '`') || (c == '|') || (c == '~')

  /**
   * Matches `H1Validation.isHeaderValue`, which rejects controls, DEL and
   * obs-text.
   */
  def isHeaderValueByte(value: Int): Boolean =
    value >= 0x20 && value != 0x7f && value < 0x80

  def isValidTarget(s: String): Boolean = {
    var i = 0
    if (s.isEmpty) return false
    while (i < s.length) {
      val c = s.charAt(i)
      if (c <= 0x20 || c == 0x7f || c >= 0x80) return false
      i += 1
    }
    true
  }
}
