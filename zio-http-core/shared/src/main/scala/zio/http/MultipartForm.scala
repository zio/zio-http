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
package zio.http

import java.nio.charset.StandardCharsets

import scala.collection.mutable.ArrayBuffer

import zio.blocks.async._
import zio.blocks.chunk.{Chunk, ChunkBuilder}
import zio.blocks.mediatype.MediaTypes
import zio.blocks.maybe.Maybe
import zio.blocks.streams.Stream
import zio.blocks.streams.io.Reader

import zio.http.MultipartError.MissingBoundary
import zio.http.internal.MultipartParser

/**
 * A decoded `multipart/form-data` form.
 *
 * Obtain one with [[MultipartForm.decode]] (materialized), or stream parts
 * incrementally with [[MultipartForm.decodeStream]] (parsing is incremental
 * across input chunks, while each individual part body is buffered up to the
 * configured [[MultipartLimits]] and emitted as `Simple`, `Text` or `Binary`,
 * never `StreamingBinary`). Encode with [[MultipartForm.encode]] or
 * `Body.fromMultipartForm`.
 */
final case class MultipartForm(parts: Chunk[MultipartPart]) {

  /** Returns a new form with `part` appended. */
  def +(part: MultipartPart): MultipartForm = MultipartForm(parts :+ part)

  /** Returns the first part with the supplied field name. */
  def get(name: String): Maybe[MultipartPart] = {
    var i     = 0
    var found = Maybe.absent[MultipartPart]
    while (found.isAbsent && i < parts.length) {
      val part = parts(i)
      if (part.name == name) found = Maybe.present(part)
      i += 1
    }
    found
  }

  /** Returns every part with the supplied field name, in order. */
  def getAll(name: String): Chunk[MultipartPart] = {
    val builder = ChunkBuilder.make[MultipartPart](4)
    var i       = 0
    while (i < parts.length) {
      val part = parts(i)
      if (part.name == name) builder += part
      i += 1
    }
    builder.result()
  }

  /** Returns the text value of the first part with `name`, if it is text. */
  def getText(name: String): Maybe[String] = get(name).flatMap(_.valueString)

  /** Whether the form has no parts. */
  def isEmpty: Boolean = parts.isEmpty

  /** Whether the form has at least one part. */
  def nonEmpty: Boolean = parts.nonEmpty
}

object MultipartForm {

  /** A form with no parts. */
  val empty: MultipartForm = MultipartForm(Chunk.empty)

  /**
   * Decodes a request body as `multipart/form-data`, taking the boundary solely
   * from `request.contentType.boundary`.
   */
  def decode(request: Request, limits: MultipartLimits): Either[MultipartError, MultipartForm] =
    decodeWithBoundary(request.body, request.contentType.boundary, limits)

  /**
   * Decodes a body as `multipart/form-data`, taking the boundary solely from
   * `body.contentType.boundary`.
   */
  def decode(body: Body, limits: MultipartLimits = MultipartLimits.Default): Either[MultipartError, MultipartForm] =
    decodeWithBoundary(body, body.contentType.boundary, limits)

  /** Decodes a body with an explicitly supplied boundary. */
  def decode(
    body: Body,
    boundary: Boundary,
    limits: MultipartLimits,
  ): Either[MultipartError, MultipartForm] =
    decodeWithBoundary(body, Maybe.present(boundary), limits)

  /** Decodes a body with an explicitly supplied boundary and default limits. */
  def decode(body: Body, boundary: Boundary): Either[MultipartError, MultipartForm] =
    decode(body, boundary, MultipartLimits.Default)

  /** Decodes an in-memory byte chunk with an explicitly supplied boundary. */
  def decode(
    bytes: Chunk[Byte],
    boundary: Boundary,
    limits: MultipartLimits,
  ): Either[MultipartError, MultipartForm] =
    MultipartParser.normalizeBoundary(boundary) match {
      case Left(error)       => Left(error)
      case Right(normalized) =>
        val parser = new MultipartParser(normalized, limits)
        val events = parser.feedChunk(bytes) ++ parser.finish()
        collect(events)
    }

  /**
   * Decodes an in-memory byte chunk with an explicitly supplied boundary and
   * default limits.
   */
  def decode(bytes: Chunk[Byte], boundary: Boundary): Either[MultipartError, MultipartForm] =
    decode(bytes, boundary, MultipartLimits.Default)

  /**
   * Decodes a body incrementally as a stream of parts, taking the boundary
   * solely from `body.contentType.boundary`.
   *
   * Parts are emitted as soon as complete, but each part body is buffered up to
   * the configured [[MultipartLimits]] before it is emitted: this stream never
   * produces [[MultipartPart.StreamingBinary]] values. A binary part is
   * materialized as [[MultipartPart.Binary]], a text part as
   * [[MultipartPart.Text]], and a simple text field as
   * [[MultipartPart.Simple]]. Use a raw `Body` / `Stream[Nothing, Byte]`
   * handler parameter when incremental byte-level streaming of a single part is
   * required.
   *
   * The stream fails with a typed [[MultipartError]] on malformed input, a
   * missing boundary, or a configured limit.
   */
  def decodeStream(
    body: Body,
    limits: MultipartLimits = MultipartLimits.Default,
  ): Stream[MultipartError, MultipartPart] =
    body.contentType.boundary.toOption match {
      case None    => Stream.fail(MissingBoundary)
      case Some(b) => decodeStream(body.stream, b, limits)
    }

  /**
   * Decodes a raw byte stream incrementally as a stream of parts using the
   * supplied boundary.
   *
   * Parsing is incremental across input chunks, but each individual part's body
   * is buffered (bounded by [[MultipartLimits]]) until its terminating
   * delimiter is found, then emitted as [[MultipartPart.Simple]],
   * [[MultipartPart.Text]] or [[MultipartPart.Binary]]. This method never emits
   * [[MultipartPart.StreamingBinary]].
   */
  def decodeStream(
    stream: Stream[Nothing, Byte],
    boundary: Boundary,
    limits: MultipartLimits,
  ): Stream[MultipartError, MultipartPart] =
    MultipartParser.normalizeBoundary(boundary) match {
      case Left(error)          => Stream.fail(error)
      case Right(boundaryValue) =>
        val raw: Stream[Nothing, Either[MultipartError, MultipartPart]]                          =
          Stream.fromReaderAsync[Nothing, Either[MultipartError, MultipartPart]] {
            stream.startAsync.map { input =>
              new MultipartEventReader(input, new MultipartParser(boundaryValue, limits))
            }
          }
        val lift: Either[MultipartError, MultipartPart] => Stream[MultipartError, MultipartPart] = {
          case Right(part) => Stream.fromChunk(Chunk(part))
          case Left(error) => Stream.fail(error)
        }
        raw.flatMap(lift)
    }

  /**
   * Decodes a raw byte stream incrementally using the supplied boundary and
   * default limits.
   */
  def decodeStream(
    stream: Stream[Nothing, Byte],
    boundary: Boundary,
  ): Stream[MultipartError, MultipartPart] =
    decodeStream(stream, boundary, MultipartLimits.Default)

  /**
   * Encodes a form as `multipart/form-data` with the supplied boundary. The
   * returned body carries a `multipart/form-data; boundary=...` content type.
   *
   * The boundary is normalized with the same rules used when decoding (quoted
   * boundaries are unquoted/unescaped); an empty boundary or one containing CR
   * or LF is rejected with an [[IllegalArgumentException]] before any bytes are
   * encoded.
   */
  def encode(form: MultipartForm, boundary: Boundary): Body = {
    val rawBoundary  = MultipartParser.normalizeBoundary(boundary) match {
      case Right(normalized) => normalized
      case Left(error)       => throw new IllegalArgumentException(error.message)
    }
    val rendered     = renderBoundaryParam(rawBoundary)
    val contentType  = ContentType(
      MediaTypes.multipart.`form-data`,
      boundary = Maybe.present(Boundary(rendered)),
      charset = Maybe.absent,
    )
    val hasStreaming = form.parts.exists {
      case _: MultipartPart.StreamingBinary => true
      case _                                => false
    }
    if (hasStreaming)
      Body.fromStream(encodeStream(form, rawBoundary), contentType)
    else
      Body.fromChunk(Chunk.fromArray(encodeBytes(form, rawBoundary)), contentType)
  }

  /** Encodes a form using a randomly generated boundary. */
  def encode(form: MultipartForm): Body = encode(form, Boundary.generate)

  private def decodeWithBoundary(
    body: Body,
    boundary: Maybe[Boundary],
    limits: MultipartLimits,
  ): Either[MultipartError, MultipartForm] =
    boundary.toOption match {
      case None    => Left(MissingBoundary)
      case Some(b) =>
        MultipartParser.normalizeBoundary(b) match {
          case Left(error)       => Left(error)
          case Right(normalized) =>
            val parser = new MultipartParser(normalized, limits)
            val events = new ArrayBuffer[Either[MultipartError, MultipartPart]](8)
            var failed = false

            // Pull the body lazily in bounded chunks and feed the incremental
            // parser as they arrive. Stop pulling as soon as the parser emits
            // an error so an over-limit body is never materialized in full.
            val _ = body.stream
              .chunked(8192)
              .takeWhile(_ => !failed)
              .runForeach { chunk =>
                val produced = parser.feedChunk(chunk)
                var i        = 0
                while (i < produced.length) {
                  val event = produced(i)
                  events += event
                  event match {
                    case Left(_) => failed = true
                    case _       => ()
                  }
                  i += 1
                }
              }
            if (!failed) {
              val tail = parser.finish()
              var i    = 0
              while (i < tail.length) {
                events += tail(i)
                i += 1
              }
            }
            collect(Chunk.fromArray(events.toArray[Either[MultipartError, MultipartPart]]))
        }
    }

  private def collect(
    events: Chunk[Either[MultipartError, MultipartPart]],
  ): Either[MultipartError, MultipartForm] = {
    val builder               = ChunkBuilder.make[MultipartPart](math.max(4, events.length))
    var error: MultipartError = null
    var i                     = 0
    while (i < events.length && error == null) {
      events(i) match {
        case Right(part) => builder += part
        case Left(err)   => error = err
      }
      i += 1
    }
    if (error != null) Left(error) else Right(MultipartForm(builder.result()))
  }

  private final class MultipartEventReader(
    input: Reader.AsyncReader[Byte],
    parser: MultipartParser,
  ) extends Reader.AsyncReader[Either[MultipartError, MultipartPart]] {

    private var pending: Chunk[Either[MultipartError, MultipartPart]] = Chunk.empty
    private var index: Int                                            = 0
    private var ended: Boolean                                        = false
    private var closed: Boolean                                       = false

    def close(): Async[Unit] =
      if (closed) Async.succeed(())
      else {
        closed = true
        input.close()
      }

    def isClosed: Async[Boolean] = Async.succeed(closed || (ended && index >= pending.length))

    def readable(): Async[Boolean] = Async.succeed(!closed && (index < pending.length || !ended))

    def read[A >: Either[MultipartError, MultipartPart]](sentinel: A): Async[A] = {
      def step(): Async[A] = {
        if (closed) Async.succeed(sentinel)
        else if (index < pending.length) {
          val value = pending(index)
          index += 1
          Async.succeed(value.asInstanceOf[A])
        } else if (ended) Async.succeed(sentinel)
        else {
          input.readUpToN[Byte](8192).flatMap { chunk =>
            if (chunk.isEmpty) {
              ended = true
              index = 0
              pending = parser.finish()
              if (pending.nonEmpty) step() else Async.succeed(sentinel)
            } else {
              index = 0
              pending = parser.feedChunk(chunk)
              step()
            }
          }
        }
      }
      step()
    }
  }

  private def encodeBytes(form: MultipartForm, rawBoundary: String): Array[Byte] = {
    val boundaryBytes = rawBoundary.getBytes(StandardCharsets.UTF_8)
    val out           = new ArrayBuffer[Byte](256)
    val crlf          = "\r\n".getBytes(StandardCharsets.UTF_8)
    val partPrefix    = concatBytes(dashDash, boundaryBytes, crlf)
    val closing       = concatBytes(dashDash, boundaryBytes, dashDash, crlf)

    val parts = form.parts
    var i     = 0
    while (i < parts.length) {
      val part = parts(i)
      appendBytes(out, partPrefix)
      appendBytes(out, partHeaderBytes(part))
      appendBytes(out, partBodyBytes(part))
      appendBytes(out, crlf)
      i += 1
    }
    appendBytes(out, closing)
    toArray(out)
  }

  private def encodeStream(form: MultipartForm, rawBoundary: String): Stream[Nothing, Byte] = {
    val boundaryBytes = rawBoundary.getBytes(StandardCharsets.UTF_8)
    val crlf          = "\r\n".getBytes(StandardCharsets.UTF_8)
    val partPrefix    = concatBytes(dashDash, boundaryBytes, crlf)
    val closing       = concatBytes(dashDash, boundaryBytes, dashDash, crlf)

    val streams = ChunkBuilder.make[Stream[Nothing, Byte]](math.max(4, form.parts.length * 3 + 1))
    val parts   = form.parts
    var i       = 0
    while (i < parts.length) {
      val part = parts(i)
      streams += Stream.fromChunk(Chunk.fromArray(concatBytes(partPrefix, partHeaderBytes(part))))
      part match {
        case streaming: MultipartPart.StreamingBinary => streams += streaming.data
        case other => streams += Stream.fromChunk(Chunk.fromArray(partBodyBytes(other)))
      }
      streams += Stream.fromChunk(Chunk.fromArray(crlf))
      i += 1
    }
    streams += Stream.fromChunk(Chunk.fromArray(closing))

    var acc: Stream[Nothing, Byte] = Stream.fromChunk(Chunk.empty[Byte])
    val built                      = streams.result()
    var j                          = 0
    while (j < built.length) {
      acc = acc ++ built(j)
      j += 1
    }
    acc
  }

  private def partHeaderBytes(part: MultipartPart): Array[Byte] = {
    val sb      = new StringBuilder(128)
    sb.append("Content-Disposition: form-data; name=\"")
    sb.append(escapeParam(part.name))
    sb.append('"')
    part.filename.foreach { filename =>
      sb.append("; filename=\"")
      sb.append(escapeParam(filename))
      sb.append('"')
    }
    sb.append("\r\n")
    part match {
      case _: MultipartPart.Simple => ()
      case _                       => sb.append("Content-Type: ").append(part.contentType.render).append("\r\n")
    }
    val entries = part.headers.toChunk
    var i       = 0
    while (i < entries.length) {
      val entry = entries(i)
      val name  = entry._1
      if (!name.equalsIgnoreCase("content-disposition") && !name.equalsIgnoreCase("content-type")) {
        sb.append(name).append(": ").append(entry._2).append("\r\n")
      }
      i += 1
    }
    sb.append("\r\n")
    sb.toString.getBytes(StandardCharsets.UTF_8)
  }

  private def partBodyBytes(part: MultipartPart): Array[Byte] = part match {
    case MultipartPart.Simple(_, value, _) => value.getBytes(Charset.UTF8.name)
    case text: MultipartPart.Text          => text.value.getBytes(text.charset.name)
    case binary: MultipartPart.Binary      => binary.data.toArray[Byte]
    case _: MultipartPart.StreamingBinary  => Array.emptyByteArray
  }

  private def escapeParam(value: String): String = {
    val sb = new StringBuilder(value.length)
    var i  = 0
    while (i < value.length) {
      val c = value.charAt(i)
      if (c == '\\') sb.append("\\\\")
      else if (c == '"') sb.append("\\\"")
      else if (c == '\r' || c == '\n') sb.append(' ')
      else sb.append(c)
      i += 1
    }
    sb.toString
  }

  private def renderBoundaryParam(value: String): String =
    if (isBoundaryToken(value)) value
    else "\"" + escapeParam(value) + "\""

  private def isBoundaryToken(value: String): Boolean = {
    if (value.isEmpty) return false
    val allowed = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'()+_,-./:=?"
    var i       = 0
    var ok      = true
    while (ok && i < value.length) {
      val c = value.charAt(i)
      if (allowed.indexOf(c) < 0) ok = false
      i += 1
    }
    ok
  }

  private val dashDash = "--".getBytes(StandardCharsets.UTF_8)

  private def concatBytes(chunks: Array[Byte]*): Array[Byte] = {
    var total  = 0
    var i      = 0
    while (i < chunks.length) {
      total += chunks(i).length
      i += 1
    }
    val out    = new Array[Byte](total)
    var offset = 0
    i = 0
    while (i < chunks.length) {
      val chunk = chunks(i)
      System.arraycopy(chunk, 0, out, offset, chunk.length)
      offset += chunk.length
      i += 1
    }
    out
  }

  private def appendBytes(out: ArrayBuffer[Byte], bytes: Array[Byte]): Unit = {
    var i = 0
    while (i < bytes.length) {
      out += bytes(i)
      i += 1
    }
  }

  private def toArray(buf: ArrayBuffer[Byte]): Array[Byte] = {
    val out = new Array[Byte](buf.length)
    var i   = 0
    while (i < buf.length) {
      out(i) = buf(i)
      i += 1
    }
    out
  }
}
