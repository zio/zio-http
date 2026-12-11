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

import zio.blocks.chunk.Chunk
import zio.http.h1.{H1BodyFraming, H1Error, H1Framing, H1Header, H1Headers, H1Limits}

/**
 * Reference implementation of the pre-slice request-head pipeline: every field
 * is materialised as two `String`s during parsing, exactly as the merged
 * `H1Decoder` did before the header block landed.
 *
 * This exists only so the benchmark keeps a faithful "before" arm now that the
 * production decoder is slice-backed. It mirrors the old single-shot head parse
 * (the production decoder's per-feed resumability is measured separately by
 * `H1DecoderLinearitySpec`), including the same validation order.
 */
final case class H1StringRequest(
  method: String,
  target: String,
  headers: H1Headers,
  framing: H1BodyFraming,
)

final class H1StringDecoder(val limits: H1Limits = H1Limits.Default) {
  private val CR: Byte = 13
  private val LF: Byte = 10

  def decode(bytes: Chunk[Byte]): Either[H1Error, H1StringRequest] = {
    var pos = 0
    if (bytes.length >= 2 && bytes(0) == CR && bytes(1) == LF) pos = 2
    readLine(bytes, pos) match {
      case Left(error)       => Left(error)
      case Right(None)       => Left(H1Error.InvalidMessage("incomplete request head"))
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
                  H1Framing.resolve(headers, limits, isResponse = false, statusCode = 0, requestMethod = method) match {
                    case Left(error)    => Left(error)
                    case Right(framing) => Right(H1StringRequest(method, target, headers, framing))
                  }
            }
        }
    }
  }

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

  private def parseHeaderSection(bytes: Chunk[Byte], from: Int): Either[H1Error, H1Headers] = {
    val fields       = List.newBuilder[H1Header]
    var sectionBytes = 0
    var count        = 0
    var cursor       = from
    var done         = false
    while (!done) {
      readLine(bytes, cursor) match {
        case Left(error)                    => return Left(error)
        case Right(None)                    => return Left(H1Error.InvalidMessage("incomplete request head"))
        case Right(Some((start, end, nxt))) =>
          if (start == end) done = true
          else
            parseHeaderField(bytes, start, end) match {
              case Left(error)  => return Left(error)
              case Right(field) =>
                sectionBytes += (end - start + 2)
                count += 1
                if (field.name.length > limits.maxHeaderNameLength)
                  return Left(H1Error.HeaderNameTooLong("header name exceeds the bound: '" + field.name + "'"))
                else if (field.value.length > limits.maxHeaderValueLength)
                  return Left(H1Error.HeaderValueTooLong("header value exceeds the bound"))
                else if (sectionBytes > limits.maxHeaderSectionBytes)
                  return Left(H1Error.HeaderSectionTooLarge("header section exceeds the bound"))
                else if (count > limits.maxHeaderCount)
                  return Left(H1Error.TooManyHeaders("too many header fields"))
                else {
                  fields += field
                  cursor = nxt
                }
            }
      }
    }
    Right(H1Headers(fields.result()))
  }

  private def parseHeaderField(bytes: Chunk[Byte], start: Int, end: Int): Either[H1Error, H1Header] = {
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
    Right(H1Header(latin1(bytes, start, colon), latin1(bytes, valueStart, valueEnd)))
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
