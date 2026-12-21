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

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.blocks.streams.Stream

/**
 * One decoded part of a `multipart/form-data` body.
 *
 * Text fields are represented by [[MultipartPart.Simple]] and
 * [[MultipartPart.Text]]; file uploads by [[MultipartPart.Binary]] (bytes held
 * in memory, bounded by [[MultipartLimits.maxPartSizeBytes]]) or
 * [[MultipartPart.StreamingBinary]] (a pull-based byte stream for callers that
 * consume part contents incrementally). Every part exposes its field name, part
 * headers, declared content type and optional filename.
 */
sealed trait MultipartPart extends Product with Serializable {

  /** Value of the `name` parameter of this part's `Content-Disposition`. */
  def name: String

  /** Content type of this part. */
  def contentType: ContentType

  /** Value of the `filename` parameter of this part's `Content-Disposition`. */
  def filename: Maybe[String]

  /** All headers attached to this part, including `Content-Disposition`. */
  def headers: Headers

  /** Text value for simple/text parts, absent for binary parts. */
  def valueString: Maybe[String] = this match {
    case p: MultipartPart.Simple => Maybe.present(p.value)
    case p: MultipartPart.Text   => Maybe.present(p.value)
    case _                       => Maybe.absent
  }

  /**
   * Materialized body bytes for in-memory parts, absent for streaming parts.
   */
  def dataBytes: Maybe[Chunk[Byte]] = this match {
    case p: MultipartPart.Binary => Maybe.present(p.data)
    case p: MultipartPart.Text   => Maybe.present(Chunk.fromArray(p.value.getBytes(p.charset.name)))
    case p: MultipartPart.Simple => Maybe.present(Chunk.fromArray(p.value.getBytes(Charset.UTF8.name)))
    case _                       => Maybe.absent
  }

  /** Body as a byte stream for every part variant. */
  def dataStream: Stream[Nothing, Byte] = this match {
    case p: MultipartPart.Simple          => Stream.fromChunk(Chunk.fromArray(p.value.getBytes(Charset.UTF8.name)))
    case p: MultipartPart.Text            => Stream.fromChunk(Chunk.fromArray(p.value.getBytes(p.charset.name)))
    case p: MultipartPart.Binary          => Stream.fromChunk(p.data)
    case p: MultipartPart.StreamingBinary => p.data
  }

  /**
   * Projects a materialized part onto the blocks [[FormField]] model. Absent
   * for [[MultipartPart.StreamingBinary]], whose bytes are not materialized.
   */
  def asFormField: Maybe[FormField] = this match {
    case p: MultipartPart.Simple          => Maybe.present(FormField.Simple(p.name, p.value))
    case p: MultipartPart.Text            =>
      Maybe.present(FormField.Text(p.name, p.value, Maybe.present(p.contentType), p.filename))
    case p: MultipartPart.Binary          => Maybe.present(FormField.Binary(p.name, p.data, p.contentType, p.filename))
    case _: MultipartPart.StreamingBinary => Maybe.absent
  }
}

object MultipartPart {

  /** Plain text field without an explicit part content type. */
  final case class Simple(
    name: String,
    value: String,
    headers: Headers = Headers.empty,
  ) extends MultipartPart {
    override val contentType: ContentType = ContentType.`text/plain`
    override val filename: Maybe[String]  = Maybe.absent
  }

  /**
   * Text field with its declared content type, optional filename and headers.
   */
  final case class Text(
    name: String,
    value: String,
    contentType: ContentType = ContentType.`text/plain`,
    filename: Maybe[String] = Maybe.absent,
    headers: Headers = Headers.empty,
  ) extends MultipartPart {
    private[http] def charset: Charset = contentType.charset.getOrElse(Charset.UTF8)
  }

  /** In-memory binary part, typically a file upload. */
  final case class Binary(
    name: String,
    data: Chunk[Byte],
    contentType: ContentType = ContentType.`application/octet-stream`,
    filename: Maybe[String] = Maybe.absent,
    headers: Headers = Headers.empty,
  ) extends MultipartPart

  /**
   * Binary part whose body is exposed as a pull-based stream.
   *
   * The stream reads from the same multipart body as the decoded parts and is
   * intended for inline consumption (for example from a `decodeStream`
   * pipeline) instead of being collected after the whole form.
   */
  final case class StreamingBinary(
    name: String,
    data: Stream[Nothing, Byte],
    contentType: ContentType = ContentType.`application/octet-stream`,
    filename: Maybe[String] = Maybe.absent,
    headers: Headers = Headers.empty,
  ) extends MultipartPart

  /** Embeds a blocks form field as a part, carrying no extra part headers. */
  def fromFormField(field: FormField, headers: Headers = Headers.empty): MultipartPart = field match {
    case FormField.Simple(name, value)                       => Simple(name, value, headers)
    case FormField.Text(name, value, contentType, filename)  =>
      Text(
        name,
        value,
        contentType.getOrElse(ContentType.`text/plain`),
        filename,
        headers,
      )
    case FormField.Binary(name, data, contentType, filename) =>
      Binary(name, data, contentType, filename, headers)
  }
}
