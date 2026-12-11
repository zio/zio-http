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

import java.nio.charset.StandardCharsets

/**
 * A header section retained as one byte block plus parallel offset/length
 * arrays. Nothing is materialised as a `String` until a caller asks for it, so
 * decoding a request head copies the header bytes once and allocates four small
 * int arrays instead of two `String`s per field.
 *
 * Offsets are into [[bytes]]; names and values may be interleaved with the
 * original separators (CRLF, `:` and optional whitespace), which callers never
 * see because every accessor reads only the recorded range. The block is
 * immutable once built and owns its arrays.
 */
final class H1HeaderBlock private[h1] (
  val bytes: Array[Byte],
  val nameOffsets: Array[Int],
  val nameLengths: Array[Int],
  val valueOffsets: Array[Int],
  val valueLengths: Array[Int],
) {
  def size: Int = nameOffsets.length

  def isEmpty: Boolean = nameOffsets.isEmpty

  def nameAt(index: Int): String =
    new String(bytes, nameOffsets(index), nameLengths(index), StandardCharsets.ISO_8859_1)

  def valueAt(index: Int): String =
    new String(bytes, valueOffsets(index), valueLengths(index), StandardCharsets.ISO_8859_1)

  /** Materialises the whole section as `H1Header` values (tests, encoder). */
  def fields: List[H1Header] = {
    val builder = List.newBuilder[H1Header]
    var i       = 0
    while (i < nameOffsets.length) {
      builder += H1Header(nameAt(i), valueAt(i))
      i += 1
    }
    builder.result()
  }

  /** Only the values of headers named `name` are materialised. */
  def headerValues(name: String): List[String] = {
    val builder = List.newBuilder[String]
    var i       = 0
    while (i < nameOffsets.length) {
      if (H1HeaderBlock.asciiEqualsIgnoreCase(bytes, nameOffsets(i), nameLengths(i), name)) builder += valueAt(i)
      i += 1
    }
    builder.result()
  }

  /**
   * The first value of the field named `name`, or `null` when the section has
   * no such field; at most one value is materialised and no `List` is built.
   * The `null` is a local sentinel with a single guard at every call site - a
   * real field value is never null.
   */
  def firstValue(name: String): String | Null = {
    var i = 0
    while (i < nameOffsets.length) {
      if (H1HeaderBlock.asciiEqualsIgnoreCase(bytes, nameOffsets(i), nameLengths(i), name)) return valueAt(i)
      i += 1
    }
    null
  }

  /** How many fields are named `name`; allocation-free. */
  def countOf(name: String): Int = {
    var i     = 0
    var count = 0
    while (i < nameOffsets.length) {
      if (H1HeaderBlock.asciiEqualsIgnoreCase(bytes, nameOffsets(i), nameLengths(i), name)) count += 1
      i += 1
    }
    count
  }

  def contains(name: String): Boolean = {
    var i     = 0
    var found = false
    while (!found && i < nameOffsets.length) {
      found = H1HeaderBlock.asciiEqualsIgnoreCase(bytes, nameOffsets(i), nameLengths(i), name)
      i += 1
    }
    found
  }
}

object H1HeaderBlock {
  val Empty: H1HeaderBlock =
    new H1HeaderBlock(
      Array.emptyByteArray,
      Array.emptyIntArray,
      Array.emptyIntArray,
      Array.emptyIntArray,
      Array.emptyIntArray,
    )

  /**
   * Collects field ranges while a header section is parsed. Offsets are
   * absolute positions in the decoder's read buffer; [[rebase]] keeps them
   * valid when the buffer compacts between feeds, and [[result]] copies the
   * section out of the buffer exactly once.
   */
  final class Builder {
    private var nameOffsets  = new Array[Int](8)
    private var nameLengths  = new Array[Int](8)
    private var valueOffsets = new Array[Int](8)
    private var valueLengths = new Array[Int](8)
    private var count        = 0

    def add(nameOffset: Int, nameLength: Int, valueOffset: Int, valueLength: Int): Unit = {
      if (count == nameOffsets.length) grow()
      nameOffsets(count) = nameOffset
      nameLengths(count) = nameLength
      valueOffsets(count) = valueOffset
      valueLengths(count) = valueLength
      count += 1
    }

    /**
     * Shifts every recorded offset left by `delta` after a buffer compaction.
     */
    def rebase(delta: Int): Unit = {
      var i = 0
      while (i < count) {
        nameOffsets(i) -= delta
        valueOffsets(i) -= delta
        i += 1
      }
    }

    def reset(): Unit = count = 0

    /**
     * Copies `source[sectionStart, sectionEnd)` into a retained array and
     * rewrites every offset relative to that array.
     */
    def result(source: Array[Byte], sectionStart: Int, sectionEnd: Int): H1HeaderBlock =
      if (count == 0) Empty
      else {
        val retained  = new Array[Byte](sectionEnd - sectionStart)
        System.arraycopy(source, sectionStart, retained, 0, retained.length)
        val names     = new Array[Int](count)
        val nameLens  = new Array[Int](count)
        val values    = new Array[Int](count)
        val valueLens = new Array[Int](count)
        var i         = 0
        while (i < count) {
          names(i) = nameOffsets(i) - sectionStart
          nameLens(i) = nameLengths(i)
          values(i) = valueOffsets(i) - sectionStart
          valueLens(i) = valueLengths(i)
          i += 1
        }
        new H1HeaderBlock(retained, names, nameLens, values, valueLens)
      }

    private def grow(): Unit = {
      val grown = nameOffsets.length * 2
      nameOffsets = java.util.Arrays.copyOf(nameOffsets, grown)
      nameLengths = java.util.Arrays.copyOf(nameLengths, grown)
      valueOffsets = java.util.Arrays.copyOf(valueOffsets, grown)
      valueLengths = java.util.Arrays.copyOf(valueLengths, grown)
    }
  }

  private[h1] def asciiEqualsIgnoreCase(bytes: Array[Byte], offset: Int, length: Int, name: String): Boolean = {
    if (length != name.length) return false
    var i = 0
    while (i < length) {
      val b        = bytes(offset + i) & 0xff
      val expected = name.charAt(i).toInt
      val foldedB  = if (b >= 'A' && b <= 'Z') b + ('a' - 'A') else b
      val foldedE  = if (expected >= 'A' && expected <= 'Z') expected + ('a' - 'A') else expected
      if (foldedB != foldedE) return false
      i += 1
    }
    true
  }
}
