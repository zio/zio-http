package zio.http.h2.hpack

import zio.blocks.chunk.Chunk

object IntegerCodec {
  private val MaxContinuationBytes = 5

  private[hpack] final class IntOut {
    var value: Int    = 0
    var consumed: Int = 0
  }

  def encodeInt(value: Int, prefixBits: Int): Chunk[Byte] = {
    require(prefixBits >= 1 && prefixBits <= 8, s"prefixBits must be between 1 and 8: $prefixBits")
    require(value >= 0, s"HPACK integers must be non-negative: $value")

    val maxPrefixValue = (1 << prefixBits) - 1
    val builder        = Chunk.newBuilder[Byte]

    if (value < maxPrefixValue) builder += value.toByte
    else {
      builder += maxPrefixValue.toByte

      var remainder = value - maxPrefixValue
      while (remainder >= 128) {
        builder += ((remainder & 0x7f) | 0x80).toByte
        remainder >>>= 7
      }
      builder += remainder.toByte
    }

    builder.result()
  }

  def decodeInt(bytes: Chunk[Byte], offset: Int, prefixBits: Int): Either[String, (Int, Int)] =
    decodeInt(bytes.toArray, offset, prefixBits)

  def decodeInt(bytes: Array[Byte], offset: Int, prefixBits: Int): Either[String, (Int, Int)] = {
    val out   = new IntOut
    val error = decodeInt(bytes, offset, prefixBits, out)
    if (error != null) Left(error)
    else Right((out.value, out.consumed))
  }

  private[hpack] def decodeInt(bytes: Array[Byte], offset: Int, prefixBits: Int, out: IntOut): String | Null = {
    if (prefixBits < 1 || prefixBits > 8) return s"Invalid HPACK integer prefix size: $prefixBits"
    if (offset < 0 || offset >= bytes.length) return s"Invalid HPACK integer offset: $offset"

    val mask           = (1 << prefixBits) - 1
    val firstByte      = bytes(offset) & 0xff
    val initialValue   = firstByte & mask
    val maxPrefixValue = mask

    if (initialValue < maxPrefixValue) {
      out.value = initialValue
      out.consumed = 1
      null
    } else {
      var value        = maxPrefixValue
      var shift        = 0
      var index        = offset + 1
      var consumed     = 1
      var continuation = true
      var loops        = 0

      while (continuation) {
        if (index >= bytes.length) return "Truncated HPACK integer"
        if (loops >= MaxContinuationBytes) return "HPACK integer uses too many continuation bytes"

        val nextByte = bytes(index) & 0xff
        val addend   = (nextByte & 0x7f) << shift

        if (shift >= 31 || addend < 0 || Int.MaxValue - value < addend)
          return "HPACK integer overflow"

        value += addend
        continuation = (nextByte & 0x80) != 0
        shift += 7
        index += 1
        consumed += 1
        loops += 1
      }

      out.value = value
      out.consumed = consumed
      null
    }
  }
}
