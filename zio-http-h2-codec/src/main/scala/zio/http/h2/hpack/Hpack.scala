package zio.http.h2.hpack

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

import scala.collection.mutable.ListBuffer

import zio.blocks.chunk.Chunk

final case class HeaderField(name: String, value: String, sensitive: Boolean = false)

object Hpack {
  def encode(headers: List[HeaderField]): Chunk[Byte] = new HpackEncoder().encode(headers)

  def decode(bytes: Chunk[Byte]): Either[String, List[HeaderField]] = new HpackDecoder().decode(bytes)
}

final class HpackCodec(initialMaxTableSize: Int = 4096, maxAllowedTableSize: Int = 4096) {
  private val encoder = new HpackEncoder(initialMaxTableSize)
  private val decoder = new HpackDecoder(initialMaxTableSize, maxAllowedTableSize)
  private val lock    = new Object

  def encode(headers: List[HeaderField]): Chunk[Byte] =
    lock.synchronized(encoder.encode(headers))

  def decode(bytes: Chunk[Byte]): Either[String, List[HeaderField]] =
    lock.synchronized(decoder.decode(bytes))
}

final class HpackEncoder(initialMaxTableSize: Int = 4096) {
  private val dynamicTable     = new DynamicTable(initialMaxTableSize)
  private var pendingMinSize   = -1
  private var pendingFinalSize = -1

  def setMaxTableSize(newMaxTableSize: Int): Unit = {
    dynamicTable.setMaxSize(newMaxTableSize)
    pendingMinSize = if (pendingMinSize < 0) newMaxTableSize else math.min(pendingMinSize, newMaxTableSize)
    pendingFinalSize = newMaxTableSize
  }

  def encode(headers: List[HeaderField]): Chunk[Byte] = {
    val output = new ByteArrayOutputStream()
    emitPendingTableSizeUpdates(output)

    headers.foreach { header =>
      val normalized = header.copy(name = DynamicTable.normalizeName(header.name))
      if (normalized.sensitive) encodeLiteral(output, normalized, LiteralNeverIndexed)
      else {
        val exactIndex = findExactIndex(normalized)
        if (exactIndex > 0) encodeIndexed(output, exactIndex)
        else if (dynamicTable.maximumSize == 0) encodeLiteral(output, normalized, LiteralWithoutIndexing)
        else {
          encodeLiteral(output, normalized, LiteralIncrementalIndexing)
          dynamicTable.add(normalized.copy(sensitive = false))
        }
      }
    }

    Chunk.fromArray(output.toByteArray)
  }

  private def emitPendingTableSizeUpdates(output: ByteArrayOutputStream): Unit = {
    val finalSize = pendingFinalSize
    if (finalSize >= 0) {
      val minimum = pendingMinSize
      if (minimum >= 0 && minimum != finalSize) writePrefixedInteger(output, minimum, 5, 0x20)
      writePrefixedInteger(output, finalSize, 5, 0x20)
    }
    pendingMinSize = -1
    pendingFinalSize = -1
  }

  private def encodeIndexed(output: ByteArrayOutputStream, index: Int): Unit =
    writePrefixedInteger(output, index, 7, 0x80)

  private def encodeLiteral(
    output: ByteArrayOutputStream,
    header: HeaderField,
    representation: LiteralRepresentation,
  ): Unit = {
    val nameIndex = findNameIndex(header.name)
    writePrefixedInteger(output, if (nameIndex > 0) nameIndex else 0, representation.prefixBits, representation.mask)
    if (nameIndex <= 0) writeStringLiteral(output, header.name)
    writeStringLiteral(output, header.value)
  }

  private def writePrefixedInteger(
    output: ByteArrayOutputStream,
    value: Int,
    prefixBits: Int,
    prefixMask: Int,
  ): Unit = {
    val encoded = IntegerCodec.encodeInt(value, prefixBits).toArray
    encoded(0) = (encoded(0) | prefixMask).toByte
    output.write(encoded)
  }

  private def writeStringLiteral(output: ByteArrayOutputStream, value: String): Unit = {
    val rawBytes      = value.getBytes(StandardCharsets.UTF_8)
    val huffmanBytes  = HuffmanCodec.encode(value).toArray
    val useHuffman    = huffmanBytes.length < rawBytes.length
    val encodedBytes  = if (useHuffman) huffmanBytes else rawBytes
    val encodedLength = IntegerCodec.encodeInt(encodedBytes.length, 7).toArray

    if (useHuffman) encodedLength(0) = (encodedLength(0) | 0x80).toByte
    output.write(encodedLength)
    output.write(encodedBytes)
  }

  private def findExactIndex(header: HeaderField): Int = {
    val staticIndex = StaticTable.indexOf(header)
    if (staticIndex > 0) staticIndex
    else {
      val dynamicIndex = dynamicTable.indexOf(header)
      if (dynamicIndex > 0) StaticTable.length + dynamicIndex else -1
    }
  }

  private def findNameIndex(name: String): Int = {
    val staticIndex = StaticTable.indexOfName(name)
    if (staticIndex > 0) staticIndex
    else {
      val dynamicIndex = dynamicTable.indexOfName(name)
      if (dynamicIndex > 0) StaticTable.length + dynamicIndex else -1
    }
  }
}

final class HpackDecoder(initialMaxTableSize: Int = 4096, maxAllowedTableSize: Int = 4096) {
  private val dynamicTable               = new DynamicTable(initialMaxTableSize)
  private val intOut                     = new IntegerCodec.IntOut
  private var scratchHeader: HeaderField = null
  private var scratchText: String        = null
  private var scratchConsumed: Int       = 0

  def decode(bytes: Chunk[Byte]): Either[String, List[HeaderField]] = {
    val input   = bytes.toArray
    val headers = ListBuffer.empty[HeaderField]
    var offset  = 0
    var sawHead = false

    while (offset < input.length) {
      val current = input(offset) & 0xff

      if ((current & 0x80) != 0) {
        val error = decodeIndexed(input, offset)
        if (error != null) return Left(error)
        headers += scratchHeader
        offset += scratchConsumed
        sawHead = true
      } else if ((current & 0x40) != 0) {
        val error  = decodeLiteral(input, offset, 6, shouldIndex = true, sensitive = false)
        if (error != null) return Left(error)
        val header = scratchHeader
        headers += header
        dynamicTable.add(header.copy(sensitive = false))
        offset += scratchConsumed
        sawHead = true
      } else if ((current & 0x20) != 0) {
        if (sawHead) return Left("HPACK dynamic table size update must appear before header fields in a block")
        val error   = IntegerCodec.decodeInt(input, offset, 5, intOut)
        if (error != null) return Left(error)
        val newSize = intOut.value
        if (newSize > maxAllowedTableSize) return Left(s"HPACK dynamic table size update exceeds limit: $newSize")
        dynamicTable.setMaxSize(newSize)
        offset += intOut.consumed
      } else if ((current & 0x10) != 0) {
        val error = decodeLiteral(input, offset, 4, shouldIndex = false, sensitive = true)
        if (error != null) return Left(error)
        headers += scratchHeader
        offset += scratchConsumed
        sawHead = true
      } else {
        val error = decodeLiteral(input, offset, 4, shouldIndex = false, sensitive = false)
        if (error != null) return Left(error)
        headers += scratchHeader
        offset += scratchConsumed
        sawHead = true
      }
    }

    Right(headers.toList)
  }

  private def decodeIndexed(input: Array[Byte], offset: Int): String | Null = {
    val error       = IntegerCodec.decodeInt(input, offset, 7, intOut)
    if (error != null) return error
    val index       = intOut.value
    val consumed    = intOut.consumed
    if (index == 0) return "Indexed header field representation cannot use index 0"
    val headerError = resolveHeader(index)
    if (headerError != null) return headerError
    scratchConsumed = consumed
    null
  }

  private def decodeLiteral(
    input: Array[Byte],
    offset: Int,
    prefixBits: Int,
    shouldIndex: Boolean,
    sensitive: Boolean,
  ): String | Null = {
    val nameIndexError = IntegerCodec.decodeInt(input, offset, prefixBits, intOut)
    if (nameIndexError != null) return nameIndexError
    val nameIndex      = intOut.value
    val nameIndexBytes = intOut.consumed
    val nameStart      = offset + nameIndexBytes

    val name: String =
      if (nameIndex == 0) {
        val nameError = decodeStringLiteral(input, nameStart)
        if (nameError != null) return nameError
        scratchText
      } else {
        val headerError = resolveHeader(nameIndex)
        if (headerError != null) return headerError
        scratchHeader.name
      }

    val nameBytes  = if (nameIndex == 0) scratchConsumed else 0
    val valueStart = nameStart + nameBytes
    val valueError = decodeStringLiteral(input, valueStart)
    if (valueError != null) return valueError
    val value      = scratchText
    val valueBytes = scratchConsumed

    scratchHeader = HeaderField(DynamicTable.normalizeName(name), value, sensitive)
    scratchConsumed = nameIndexBytes + nameBytes + valueBytes
    null
  }

  private def decodeStringLiteral(input: Array[Byte], offset: Int): String | Null = {
    if (offset >= input.length) return "Truncated HPACK string literal"
    val huffmanEncoded = (input(offset) & 0x80) != 0
    val lengthError    = IntegerCodec.decodeInt(input, offset, 7, intOut)
    if (lengthError != null) return lengthError
    val length         = intOut.value
    val consumed       = intOut.consumed
    val dataOffset     = offset + consumed
    val dataEnd        = dataOffset + length

    if (length < 0 || dataEnd > input.length) return "Truncated HPACK string literal data"
    val data = java.util.Arrays.copyOfRange(input, dataOffset, dataEnd)

    if (huffmanEncoded) {
      HuffmanCodec.decode(Chunk.fromArray(data)) match {
        case Left(error)  => return error
        case Right(value) => scratchText = value
      }
    } else scratchText = new String(data, StandardCharsets.UTF_8)

    scratchConsumed = consumed + length
    null
  }

  private def resolveHeader(index: Int): String | Null = {
    if (index <= StaticTable.length) {
      val header = StaticTable.get(index)
      if (header == null) return s"Invalid static table index: $index"
      scratchHeader = header
    } else {
      val dynamicIndex = index - StaticTable.length
      val header       = dynamicTable.get(dynamicIndex)
      if (header == null) return s"Invalid dynamic table index: $dynamicIndex (combined index $index)"
      scratchHeader = header
    }
    null
  }
}

private sealed trait LiteralRepresentation {
  def prefixBits: Int
  def mask: Int
}

private case object LiteralIncrementalIndexing extends LiteralRepresentation {
  val prefixBits: Int = 6
  val mask: Int       = 0x40
}

private case object LiteralWithoutIndexing extends LiteralRepresentation {
  val prefixBits: Int = 4
  val mask: Int       = 0x00
}

private case object LiteralNeverIndexed extends LiteralRepresentation {
  val prefixBits: Int = 4
  val mask: Int       = 0x10
}
