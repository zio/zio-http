/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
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

package zio.http.h1

import zio.blocks.chunk.Chunk

final case class H1Header(name: String, value: String)

object H1Header {
  def fromStrings(name: String, value: String): Either[H1Error, H1Header] = {
    if (!H1Validation.isToken(name)) Left(H1Error.InvalidMessage("invalid header name: '" + name + "'"))
    else if (!H1Validation.isHeaderValue(value)) Left(H1Error.InvalidMessage("invalid header value: '" + value + "'"))
    else Right(H1Header(name, value))
  }
}

/**
 * A decoded header section. The decoder emits the slice-backed
 * [[H1Headers.Slices]] variant, which materialises a `String` only on access;
 * constructed headers (responses, tests, the encoder) use [[H1Headers.Eager]].
 * Both variants compare equal when they carry the same fields, so the eager
 * view is a drop-in oracle for the slice form.
 */
sealed abstract class H1Headers {
  def fields: List[H1Header]

  def headerValues(name: String): List[String]

  /**
   * The first value of `name`, or `null` when absent. Materialises at most one
   * value and never builds a `List`, so per-request lookups (`Host`,
   * `Content-Length`, `Transfer-Encoding`, `Expect`) allocate nothing on the
   * hit path. The `null` is a local sentinel; a field value is never null.
   */
  def firstHeaderValue(name: String): String | Null

  /** How many fields are named `name`; allocation-free. */
  def headerValueCount(name: String): Int

  def contains(name: String): Boolean

  /**
   * The retained block for slice-backed headers; [[H1HeaderBlock.Empty]] for
   * eager ones.
   */
  def headerBlock: H1HeaderBlock

  def isSliceBacked: Boolean

  final override def equals(other: Any): Boolean =
    other match {
      case that: H1Headers => (this eq that) || fields == that.fields
      case _               => false
    }

  final override def hashCode(): Int = fields.hashCode()

  final override def toString: String = fields.mkString("H1Headers(", ", ", ")")
}

object H1Headers {
  final class Eager(val fields: List[H1Header]) extends H1Headers {
    def headerValues(name: String): List[String] =
      fields.collect { case H1Header(n, v) if n.equalsIgnoreCase(name) => v }

    def firstHeaderValue(name: String): String | Null = {
      var rest = fields
      while (rest.nonEmpty) {
        val field = rest.head
        if (field.name.equalsIgnoreCase(name)) return field.value
        rest = rest.tail
      }
      null
    }

    def headerValueCount(name: String): Int = {
      var rest  = fields
      var count = 0
      while (rest.nonEmpty) {
        if (rest.head.name.equalsIgnoreCase(name)) count += 1
        rest = rest.tail
      }
      count
    }

    def contains(name: String): Boolean = fields.exists(_.name.equalsIgnoreCase(name))

    def headerBlock: H1HeaderBlock = H1HeaderBlock.Empty

    def isSliceBacked: Boolean = false
  }

  final class Slices(private[h1] val block: H1HeaderBlock) extends H1Headers {
    def fields: List[H1Header] = block.fields

    def headerValues(name: String): List[String] = block.headerValues(name)

    def firstHeaderValue(name: String): String | Null = block.firstValue(name)

    def headerValueCount(name: String): Int = block.countOf(name)

    def contains(name: String): Boolean = block.contains(name)

    def headerBlock: H1HeaderBlock = block

    def isSliceBacked: Boolean = true
  }

  def apply(fields: List[H1Header]): H1Headers = new Eager(fields)

  private[h1] def fromBlock(block: H1HeaderBlock): H1Headers =
    if (block.isEmpty) Empty else new Slices(block)

  val Empty: H1Headers = new Eager(Nil)
}

sealed trait H1BodyFraming extends Product with Serializable

object H1BodyFraming {
  case object Empty                    extends H1BodyFraming
  final case class Fixed(length: Long) extends H1BodyFraming
  case object Chunked                  extends H1BodyFraming
}

final case class H1Request(
  method: String,
  target: String,
  headers: H1Headers,
  body: Chunk[Byte],
  framing: H1BodyFraming,
  trailers: H1Headers,
)

final case class H1Response(
  status: Int,
  reason: String,
  headers: H1Headers,
  body: Chunk[Byte],
  framing: H1BodyFraming,
  trailers: H1Headers,
)

sealed trait H1ConnectionPreference extends Product with Serializable

object H1ConnectionPreference {
  case object KeepAlive extends H1ConnectionPreference
  case object Close     extends H1ConnectionPreference
}

private[h1] object H1Validation {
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

  def isHeaderValue(s: String): Boolean = {
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c < 0x20 || c == 0x7f || c >= 0x80) return false
      i += 1
    }
    true
  }

  /**
   * Byte-level twin of [[isTokenChar]]; the decoder validates names in place.
   */
  def isTokenByte(b: Byte): Boolean = isTokenChar((b & 0xff).toChar)

  /**
   * Byte-level twin of [[isHeaderValue]]: rejects controls, DEL and obs-text.
   */
  def isHeaderValueByte(b: Byte): Boolean = {
    val value = b & 0xff
    value >= 0x20 && value != 0x7f && value < 0x80
  }

  def isReasonPhrase(s: String): Boolean = {
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c < 0x20 || c == 0x7f) return false
      i += 1
    }
    true
  }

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

  def trimOWS(s: String): String = {
    var from = 0
    var to   = s.length
    while (from < to && (s.charAt(from) == ' ' || s.charAt(from) == '\t')) from += 1
    while (to > from && (s.charAt(to - 1) == ' ' || s.charAt(to - 1) == '\t')) to -= 1
    if (from == 0 && to == s.length) s else s.substring(from, to)
  }

  def equalsIgnoreCase(a: String, b: String): Boolean =
    a.length == b.length && a.equalsIgnoreCase(b)

  /**
   * Parses a non-negative decimal `Content-Length` value, returning `-1` when
   * the value is empty, non-decimal or overflows. The sentinel replaces
   * `Either[H1Error, Long]`: every failure maps to the same
   * `H1Error.InvalidMessage("invalid Content-Length: '<raw>'")`, so the caller
   * rebuilds it only on the (cold) error path instead of allocating a `Right`
   * per request.
   */
  def parseContentLength(raw: String): Long = {
    if (raw.isEmpty) return -1L
    var i      = 0
    var value  = 0L
    val length = raw.length
    while (i < length) {
      val c     = raw.charAt(i)
      if (c < '0' || c > '9') return -1L
      val digit = (c - '0').toLong
      if (value > (Long.MaxValue - digit) / 10L) return -1L
      value = value * 10L + digit
      i += 1
    }
    value
  }

  /**
   * Parses a hexadecimal chunk size, returning `-1` on an empty value, a
   * non-hex digit or overflow. See [[parseContentLength]] for the sentinel
   * contract; a real chunk size is never negative (zero is the terminal chunk).
   */
  def parseChunkSize(raw: String): Long = {
    if (raw.isEmpty) return -1L
    var i     = 0
    var value = 0L
    while (i < raw.length) {
      val c     = raw.charAt(i)
      val digit =
        if (c >= '0' && c <= '9') (c - '0').toLong
        else if (c >= 'a' && c <= 'f') (c - 'a' + 10).toLong
        else if (c >= 'A' && c <= 'F') (c - 'A' + 10).toLong
        else return -1L
      if ((value & 0xf000000000000000L) != 0L) return -1L
      value = (value << 4) | digit
      i += 1
    }
    value
  }
}

/**
 * A request head emitted as soon as the header section completes, before any
 * body byte is consumed. The driver decides the [[BodyPolicy]] from it; the
 * codec never performs I/O, so `Expect: 100-continue` is an event here rather
 * than a write inside the parser.
 */
final case class H1Head(
  method: String,
  target: String,
  headers: H1Headers,
  framing: H1BodyFraming,
  expectContinue: Boolean,
)

/**
 * How the decoder should treat the body of the head it just emitted.
 *
 *   - [[BodyPolicy.Buffer]]: retain the body (today's behaviour).
 *   - [[BodyPolicy.Discard]]: consume exactly the framed body bytes so the
 *     connection stays in sync, but do not retain them; the emitted request
 *     carries an empty body.
 *   - [[BodyPolicy.Stream]]: reserved for a future pull-based body seam; the
 *     synchronous handler contract cannot consume a live body, so the decoder
 *     treats it as `Buffer` (and no engine selects it yet).
 */
sealed trait BodyPolicy

object BodyPolicy {
  case object Buffer  extends BodyPolicy
  case object Discard extends BodyPolicy
  case object Stream  extends BodyPolicy
}
