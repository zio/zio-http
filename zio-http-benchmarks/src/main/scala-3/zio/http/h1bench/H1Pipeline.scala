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
import zio.http.h1.{H1Decoder, H1Error, H1Headers, H1ModelConversion}
import zio.http.{Headers, HeadersBuilder}

/**
 * The header pipelines under measurement, shared by the benchmark and the
 * equivalence spec so both exercise identical work:
 *
 *   - [[base]]: the pre-slice shape - a `String` per name and value during
 *     decode ([[H1StringDecoder]]), then `toFieldPairs` -> `HeadersBuilder`.
 *   - [[slice]]: the reference slice decoder retaining one byte block, then
 *     `Headers.fromSlices` over those arrays without copying.
 *   - [[production]]: the shipped `H1Decoder` (slice-backed) into
 *     `Headers.fromSlices`, i.e. exactly what `H1Transport.buildHeaders` does.
 */
object H1Pipeline {

  def base(wire: Chunk[Byte]): Either[H1Error, Headers] =
    new H1StringDecoder().decode(wire) match {
      case Right(request) => Right(buildHeaders(H1ModelConversion.toFieldPairs(request.headers)))
      case Left(error)    => Left(error)
    }

  def slice(wire: Chunk[Byte]): Either[H1Error, Headers] =
    new H1SliceDecoder().decode(wire) match {
      case Right(request) =>
        val block = request.headers
        Headers.fromSlices(
          IArray.unsafeFromArray(block.bytes),
          IArray.unsafeFromArray(block.nameOffsets),
          IArray.unsafeFromArray(block.nameLengths),
          IArray.unsafeFromArray(block.valueOffsets),
          IArray.unsafeFromArray(block.valueLengths),
        ) match {
          case Right(built)  => Right(built)
          case Left(message) => Left(H1Error.InvalidMessage(message))
        }
      case Left(error)    => Left(error)
    }

  /**
   * Production decode with a caller-owned decoder (reuse it across operations).
   */
  def production(wire: Chunk[Byte], decoder: H1Decoder): Either[H1Error, Headers] =
    decoder.feed(wire) match {
      case Right(request :: _) => fromBlock(request.headers)
      case Right(Nil)          => Left(H1Error.InvalidMessage("no request decoded"))
      case Left(error)         => Left(error)
    }

  def production(wire: Chunk[Byte]): Either[H1Error, Headers] =
    production(wire, new H1Decoder())

  /**
   * The shipped decode plus the old eager conversion, for an apples-to-apples
   * A/B.
   */
  def eager(wire: Chunk[Byte], decoder: H1Decoder): Either[H1Error, Headers] =
    decoder.feed(wire) match {
      case Right(request :: _) => Right(buildHeaders(H1ModelConversion.toFieldPairs(request.headers)))
      case Right(Nil)          => Left(H1Error.InvalidMessage("no request decoded"))
      case Left(error)         => Left(error)
    }

  private def fromBlock(headers: H1Headers): Either[H1Error, Headers] =
    if (!headers.isSliceBacked) Right(buildHeaders(H1ModelConversion.toFieldPairs(headers)))
    else {
      val block = headers.headerBlock
      Headers.fromSlices(
        IArray.unsafeFromArray(block.bytes),
        IArray.unsafeFromArray(block.nameOffsets),
        IArray.unsafeFromArray(block.nameLengths),
        IArray.unsafeFromArray(block.valueOffsets),
        IArray.unsafeFromArray(block.valueLengths),
      ) match {
        case Right(built)  => Right(built)
        case Left(message) => Left(H1Error.InvalidMessage(message))
      }
    }

  /** Exact copy of the transport's eager `buildHeaders` fallback. */
  private def buildHeaders(pairs: List[(String, String)]): Headers = {
    val builder = HeadersBuilder.make(pairs.length)
    var rest    = pairs
    while (rest.nonEmpty) {
      val pair = rest.head
      builder.add(pair._1, pair._2)
      rest = rest.tail
    }
    builder.build()
  }
}
