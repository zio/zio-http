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
package zio.http.endpoint

import scala.util.control.NonFatal

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.binding.Binding
import zio.blocks.schema.binding.{HasBinding, RegisterOffset, Registers}
import zio.blocks.schema.{Reflect, Schema}
import zio.blocks.typeid.TypeId

import zio.http.{Body, ContentType, MultipartForm, MultipartPart}

/**
 * Schema-driven mapping between a `multipart/form-data` [[MultipartForm]] and
 * an endpoint body value.
 *
 * Mapping rules:
 *   - A [[MultipartForm]] body is passed through unchanged (detected from the
 *     schema type id or the runtime value on encode).
 *   - A product (record) schema maps each field to a part named after the
 *     field; nested records use dotted names (`address.city`).
 *   - Text/scalar fields decode from the part's text value and encode as
 *     [[MultipartPart.Simple]]; sequence fields whose element schema is `Byte`
 *     (`Chunk[Byte]` and `Array[Byte]`) decode from part bytes and encode as
 *     [[MultipartPart.Binary]].
 *   - A field typed `MultipartPart` (or one of its subtypes) preserves the
 *     decoded/encoded part verbatim, including filename, content type and part
 *     headers.
 *   - `Option` / `Maybe` fields may be omitted and map to absent; all other
 *     fields are required, and a missing required field is a decode error.
 *   - Unknown extra parts are ignored deterministically.
 *
 * All field traversal uses the blocks [[Schema]] reflection structure and its
 * bindings (constructor/deconstructor/registers), never runtime class
 * reflection.
 *
 * The buffered decode path materializes parts as [[MultipartPart.Simple]],
 * [[MultipartPart.Text]] or [[MultipartPart.Binary]]. A
 * [[MultipartPart.StreamingBinary]] value is preserved on encode (and streamed
 * by [[MultipartForm.encode]]); `MultipartForm.decodeStream` parses chunks
 * incrementally but buffers each part body up to `MultipartLimits` and emits
 * only `Simple`/`Text`/`Binary` parts (never `StreamingBinary`). A `Body` or
 * `Stream[Nothing, Byte]` handler parameter can stream raw bytes incrementally
 * with `body.asMultipartFormStream`.
 */
private[endpoint] object EndpointMultipartCodec {

  private given hasBinding: HasBinding[Binding] = Binding.bindingHasBinding

  private val MultipartFormTypeName = "zio.http.MultipartForm"
  private val MultipartPartTypeName = "zio.http.MultipartPart"

  private val DefaultBinaryContentType: ContentType = ContentType.`application/octet-stream`

  private val byteChunkTypeName = TypeId.of[Chunk[Byte]].fullName
  private val byteArrayTypeName = TypeId.of[Array[Byte]].fullName

  def isMultipartFormData(mediaType: MediaType): Boolean =
    mediaType.mainType.equalsIgnoreCase("multipart") &&
      mediaType.subType.equalsIgnoreCase("form-data")

  def shouldEncodeMultipart[A](
    schema: Schema[A],
    mediaTypes: Chunk[MediaType],
    acceptHeader: Option[String],
    value: A,
  ): Boolean = {
    val selected = EndpointCodec.selectMediaType(mediaTypes, acceptHeader)
    value.isInstanceOf[MultipartForm] ||
    isMultipartFormSchema(schema) ||
    (mediaTypes.nonEmpty && isMultipartFormData(selected))
  }

  def encodeBody[A](schema: Schema[A], value: A): Either[String, Body] =
    encodeForm(schema, value).map(MultipartForm.encode(_))

  def encodeForm[A](schema: Schema[A], value: A): Either[String, MultipartForm] =
    value match {
      case form: MultipartForm => Right(form)
      case _                   =>
        if (isMultipartFormSchema(schema))
          Left(s"A value of type ${schema.reflect.typeId.fullName} is not a MultipartForm")
        else
          try encodeReflect(schema.reflect, value, "").map(parts => MultipartForm(Chunk.fromIterable(parts)))
          catch {
            case NonFatal(e) =>
              Left(s"Cannot encode multipart form from ${schema.reflect.typeId.fullName}: ${e.getMessage}")
          }
    }

  def decodeForm[A](schema: Schema[A], form: MultipartForm): Either[String, A] =
    if (isMultipartFormSchema(schema)) Right(form.asInstanceOf[A])
    else
      try decodeReflect(schema.reflect, form, "").map(_.asInstanceOf[A])
      catch {
        case NonFatal(e) =>
          Left(s"Cannot decode multipart form as ${schema.reflect.typeId.fullName}: ${e.getMessage}")
      }

  private def isMultipartFormSchema[A](schema: Schema[A]): Boolean =
    schema.reflect.typeId.fullName == MultipartFormTypeName

  private def isMultipartFormReflect(reflect: Reflect[Binding, ?]): Boolean =
    reflect.typeId.fullName == MultipartFormTypeName

  private def isMultipartPartReflect(reflect: Reflect[Binding, ?]): Boolean =
    reflect.typeId.fullName == MultipartPartTypeName ||
      reflect.typeId.fullName.startsWith(MultipartPartTypeName + ".")

  private def isByteSequence(reflect: Reflect[Binding, ?]): Boolean =
    reflect.asSequenceUnknown.exists(unknown => unknown.sequence.element.typeId == TypeId.byte)

  private def isByteChunk(reflect: Reflect[Binding, ?]): Boolean =
    reflect.typeId.fullName == byteChunkTypeName

  private def isByteArray(reflect: Reflect[Binding, ?]): Boolean =
    reflect.typeId.fullName == byteArrayTypeName

  private def resolveDeferred(reflect: Reflect[Binding, ?]): Reflect[Binding, ?] =
    reflect match {
      case deferred: Reflect.Deferred[Binding, ?] => resolveDeferred(deferred.value)
      case other                                  => other
    }

  // === Decoding ===

  private def decodeReflect(
    reflect: Reflect[Binding, ?],
    form: MultipartForm,
    path: String,
  ): Either[String, Any] = {
    val resolved = resolveDeferred(reflect)
    if (isMultipartFormReflect(resolved)) Right(form)
    else if (isMultipartPartReflect(resolved)) decodePart(resolved, form, path)
    else if (resolved.isOption) decodeOption(resolved, form, path)
    else if (resolved.isMaybe) decodeMaybe(resolved, form, path)
    else if (isByteSequence(resolved)) decodeByteSequence(resolved, form, path)
    else if (resolved.typeId.fullName == "scala.Unit") Right(())
    else
      resolved match {
        case _: Reflect.Primitive[Binding, ?]        => decodePrimitive(resolved, form, path)
        case record: Reflect.Record[Binding, ?]      =>
          decodeRecord(record.asInstanceOf[Reflect.Record[Binding, Any]], form, path)
        case wrapper: Reflect.Wrapper[Binding, ?, ?] =>
          decodeWrapper(wrapper.asInstanceOf[Reflect.Wrapper[Binding, Any, Any]], form, path)
        case other                                   =>
          Left(s"Unsupported multipart field schema at '$path': ${other.typeId.fullName}")
      }
  }

  private def decodeOption(
    reflect: Reflect[Binding, ?],
    form: MultipartForm,
    path: String,
  ): Either[String, Any] =
    reflect.optionInnerType match {
      case Some(inner) =>
        if (!hasPath(form, path)) Right(None)
        else decodeReflect(inner, form, path).map(Some(_))
      case None        => Left(s"Cannot inspect Option schema at '$path'")
    }

  private def decodeMaybe(
    reflect: Reflect[Binding, ?],
    form: MultipartForm,
    path: String,
  ): Either[String, Any] =
    reflect.optionInnerType match {
      case Some(inner) =>
        if (!hasPath(form, path)) Right(Maybe.absent)
        else decodeReflect(inner, form, path).map(Maybe.present(_))
      case None        => Left(s"Cannot inspect Maybe schema at '$path'")
    }

  private def decodePrimitive(
    reflect: Reflect[Binding, ?],
    form: MultipartForm,
    path: String,
  ): Either[String, Any] =
    reflect.asPrimitive match {
      case Some(primitive) =>
        findPart(form, path) match {
          case None       => Left(s"Missing multipart field '$path'")
          case Some(part) =>
            part.valueString.toOption match {
              case None       => Left(s"Multipart field '$path' is not a text part")
              case Some(text) =>
                parsePrimitive(primitive.primitiveType.typeId, text).left
                  .map(message => s"Cannot decode multipart field '$path' from '$text': $message")
            }
        }
      case None            => Left(s"Unsupported primitive multipart field '$path'")
    }

  private def decodeByteSequence(
    reflect: Reflect[Binding, ?],
    form: MultipartForm,
    path: String,
  ): Either[String, Any] =
    findPart(form, path) match {
      case None       => Left(s"Missing multipart field '$path'")
      case Some(part) =>
        part.dataBytes.toOption match {
          case None        => Left(s"Multipart field '$path' has no materialized bytes")
          case Some(bytes) =>
            if (isByteArray(reflect)) Right(bytes.toArray)
            else if (isByteChunk(reflect)) Right(bytes)
            else Left(s"Unsupported byte collection schema at '$path': ${reflect.typeId.fullName}")
        }
    }

  private def decodePart(
    reflect: Reflect[Binding, ?],
    form: MultipartForm,
    path: String,
  ): Either[String, Any] =
    findPart(form, path) match {
      case None       => Left(s"Missing multipart field '$path'")
      case Some(part) =>
        if (partMatches(reflect.typeId.fullName, part)) Right(part)
        else Left(s"Multipart field '$path' has part type ${partName(part)}, expected ${reflect.typeId.fullName}")
    }

  private def decodeRecord(
    record: Reflect.Record[Binding, Any],
    form: MultipartForm,
    prefix: String,
  ): Either[String, Any] = {
    val deconstructor = record.deconstructor
    val registers     = Registers(deconstructor.usedRegisters)
    val fields        = record.fields
    val fieldRegs     = record.registers
    var index         = 0
    var error: String = null

    while (index < fields.length && error == null) {
      val field     = fields(index)
      val fieldPath = if (prefix.isEmpty) field.name else prefix + "." + field.name
      val decoded   =
        if (hasPath(form, fieldPath) || isOptionalOrMaybe(field.value)) decodeReflect(field.value, form, fieldPath)
        else {
          defaultValue(field.value) match {
            case Some(value) => Right(value)
            case None        => decodeReflect(field.value, form, fieldPath)
          }
        }
      decoded match {
        case Right(value)  =>
          fieldRegs(index)
            .asInstanceOf[zio.blocks.schema.binding.Register[Any]]
            .set(
              registers,
              RegisterOffset.Zero,
              value,
            )
        case Left(message) => error = message
      }
      index += 1
    }

    if (error != null) Left(error)
    else Right(record.constructor.construct(registers, RegisterOffset.Zero))
  }

  private def decodeWrapper(
    wrapper: Reflect.Wrapper[Binding, Any, Any],
    form: MultipartForm,
    path: String,
  ): Either[String, Any] = {
    val binding = wrapper.binding
    decodeReflect(wrapper.wrapped, form, path).flatMap { inner =>
      try Right(binding.wrap(inner))
      catch {
        case NonFatal(e) => Left(s"Cannot wrap multipart field '$path': ${e.getMessage}")
      }
    }
  }

  private def isOptionalOrMaybe(reflect: Reflect[Binding, ?]): Boolean = {
    val resolved = resolveDeferred(reflect)
    resolved.isOption || resolved.isMaybe
  }

  private def defaultValue(reflect: Reflect[Binding, ?]): Option[Any] =
    try resolveDeferred(reflect).getDefaultValue.map(_.asInstanceOf[Any])
    catch { case NonFatal(_) => None }

  private def hasPath(form: MultipartForm, path: String): Boolean =
    if (path.isEmpty) form.parts.nonEmpty
    else {
      val prefix = path + "."
      form.parts.exists(part => part.name == path || part.name.startsWith(prefix))
    }

  private def findPart(form: MultipartForm, path: String): Option[MultipartPart] = {
    val parts = form.parts
    var index = 0
    var found = Option.empty[MultipartPart]
    while (found.isEmpty && index < parts.length) {
      val part = parts(index)
      if (part.name == path) found = Some(part)
      index += 1
    }
    found
  }

  private def partMatches(expected: String, part: MultipartPart): Boolean =
    expected == MultipartPartTypeName || expectedSuffix(expected) == partName(part)

  private def expectedSuffix(expected: String): String = {
    val dot = expected.lastIndexOf('.')
    if (dot >= 0) expected.substring(dot + 1) else expected
  }

  private def partName(part: MultipartPart): String =
    part match {
      case _: MultipartPart.Simple          => "Simple"
      case _: MultipartPart.Text            => "Text"
      case _: MultipartPart.Binary          => "Binary"
      case _: MultipartPart.StreamingBinary => "StreamingBinary"
    }

  private def parsePrimitive(typeId: TypeId[?], text: String): Either[String, Any] =
    if (typeId == TypeId.string) Right(text)
    else if (typeId == TypeId.boolean) {
      if (text.equalsIgnoreCase("true")) Right(true)
      else if (text.equalsIgnoreCase("false")) Right(false)
      else Left("expected Boolean")
    } else if (typeId == TypeId.byte) parseNumber(text)(_.toByte, "Byte")
    else if (typeId == TypeId.short) parseNumber(text)(_.toShort, "Short")
    else if (typeId == TypeId.int) parseNumber(text)(_.toInt, "Int")
    else if (typeId == TypeId.long) parseNumber(text)(_.toLong, "Long")
    else if (typeId == TypeId.float) parseNumber(text)(_.toFloat, "Float")
    else if (typeId == TypeId.double) parseNumber(text)(_.toDouble, "Double")
    else if (typeId == TypeId.bigInt) parseNumber(text)(BigInt(_), "BigInt")
    else if (typeId == TypeId.bigDecimal) parseNumber(text)(BigDecimal(_), "BigDecimal")
    else if (typeId == TypeId.char) {
      if (text.length == 1) Right(text.charAt(0)) else Left("expected a single character")
    } else if (typeId == TypeId.unit) {
      if (text.isEmpty) Right(()) else Left("expected empty Unit value")
    } else if (typeId == TypeId.uuid) {
      try Right(java.util.UUID.fromString(text))
      catch { case NonFatal(_) => Left("expected UUID") }
    } else if (typeId == TypeId.instant) {
      try Right(java.time.Instant.parse(text))
      catch { case NonFatal(_) => Left("expected Instant") }
    } else if (typeId == TypeId.localDate) {
      try Right(java.time.LocalDate.parse(text))
      catch { case NonFatal(_) => Left("expected LocalDate") }
    } else if (typeId == TypeId.localDateTime) {
      try Right(java.time.LocalDateTime.parse(text))
      catch { case NonFatal(_) => Left("expected LocalDateTime") }
    } else if (typeId == TypeId.localTime) {
      try Right(java.time.LocalTime.parse(text))
      catch { case NonFatal(_) => Left("expected LocalTime") }
    } else if (typeId == TypeId.offsetDateTime) {
      try Right(java.time.OffsetDateTime.parse(text))
      catch { case NonFatal(_) => Left("expected OffsetDateTime") }
    } else if (typeId == TypeId.offsetTime) {
      try Right(java.time.OffsetTime.parse(text))
      catch { case NonFatal(_) => Left("expected OffsetTime") }
    } else if (typeId == TypeId.zonedDateTime) {
      try Right(java.time.ZonedDateTime.parse(text))
      catch { case NonFatal(_) => Left("expected ZonedDateTime") }
    } else if (typeId == TypeId.duration) {
      try Right(java.time.Duration.parse(text))
      catch { case NonFatal(_) => Left("expected Duration") }
    } else if (typeId == TypeId.period) {
      try Right(java.time.Period.parse(text))
      catch { case NonFatal(_) => Left("expected Period") }
    } else if (typeId == TypeId.year) {
      try Right(java.time.Year.parse(text))
      catch { case NonFatal(_) => Left("expected Year") }
    } else if (typeId == TypeId.yearMonth) {
      try Right(java.time.YearMonth.parse(text))
      catch { case NonFatal(_) => Left("expected YearMonth") }
    } else if (typeId == TypeId.month) {
      try Right(java.time.Month.valueOf(text.trim.toUpperCase(java.util.Locale.ROOT)))
      catch { case NonFatal(_) => Left("expected Month") }
    } else if (typeId == TypeId.monthDay) {
      try Right(java.time.MonthDay.parse(text))
      catch { case NonFatal(_) => Left("expected MonthDay") }
    } else if (typeId == TypeId.dayOfWeek) {
      try Right(java.time.DayOfWeek.valueOf(text.trim.toUpperCase(java.util.Locale.ROOT)))
      catch { case NonFatal(_) => Left("expected DayOfWeek") }
    } else if (typeId == TypeId.zoneId) {
      try Right(java.time.ZoneId.of(text))
      catch { case NonFatal(_) => Left("expected ZoneId") }
    } else if (typeId == TypeId.zoneOffset) {
      try Right(java.time.ZoneOffset.of(text))
      catch { case NonFatal(_) => Left("expected ZoneOffset") }
    } else if (typeId == TypeId.currency) {
      try Right(java.util.Currency.getInstance(text))
      catch { case NonFatal(_) => Left("expected Currency") }
    } else Left(s"unsupported text decoding for ${typeId.fullName}")

  private def parseNumber[A](text: String)(parse: String => A, label: String): Either[String, A] =
    try Right(parse(text))
    catch { case NonFatal(_) => Left(s"expected $label") }

  // === Encoding ===

  private def encodeReflect(
    reflect: Reflect[Binding, ?],
    value: Any,
    path: String,
  ): Either[String, List[MultipartPart]] = {
    val resolved = resolveDeferred(reflect)
    if (isMultipartFormReflect(resolved)) Left(s"Cannot encode nested MultipartForm multipart field '$path'")
    else if (isMultipartPartReflect(resolved)) encodePart(value, path)
    else if (resolved.isOption) encodeOption(resolved, value, path)
    else if (resolved.isMaybe) encodeMaybe(resolved, value, path)
    else if (isByteSequence(resolved)) encodeByteSequence(resolved, value, path)
    else if (resolved.typeId.fullName == "scala.Unit") Right(Nil)
    else
      resolved match {
        case _: Reflect.Primitive[Binding, ?]        => encodePrimitive(resolved, value, path)
        case record: Reflect.Record[Binding, ?]      =>
          encodeRecord(record.asInstanceOf[Reflect.Record[Binding, Any]], value, path)
        case wrapper: Reflect.Wrapper[Binding, ?, ?] =>
          encodeWrapper(wrapper.asInstanceOf[Reflect.Wrapper[Binding, Any, Any]], value, path)
        case other                                   =>
          Left(s"Unsupported multipart field schema at '$path': ${other.typeId.fullName}")
      }
  }

  private def encodeOption(
    reflect: Reflect[Binding, ?],
    value: Any,
    path: String,
  ): Either[String, List[MultipartPart]] =
    reflect.optionInnerType match {
      case Some(inner) =>
        value match {
          case None             => Right(Nil)
          case Some(innerValue) => encodeReflect(inner, innerValue, path)
          case _                =>
            Left(s"Expected Option value at '$path' but found ${Option(value).fold("null")(_.getClass.getName)}")
        }
      case None        => Left(s"Cannot inspect Option schema at '$path'")
    }

  private def encodeMaybe(
    reflect: Reflect[Binding, ?],
    value: Any,
    path: String,
  ): Either[String, List[MultipartPart]] =
    reflect.optionInnerType match {
      case Some(inner) =>
        value.asInstanceOf[Maybe[Any]].toOption match {
          case None             => Right(Nil)
          case Some(innerValue) => encodeReflect(inner, innerValue, path)
        }
      case None        => Left(s"Cannot inspect Maybe schema at '$path'")
    }

  private def encodePrimitive(
    reflect: Reflect[Binding, ?],
    value: Any,
    path: String,
  ): Either[String, List[MultipartPart]] =
    reflect.asPrimitive match {
      case Some(primitive) =>
        renderPrimitive(primitive.primitiveType.typeId, value).map { rendered =>
          List(MultipartPart.Simple(partNameFor(path), rendered))
        }
      case None            => Left(s"Unsupported primitive multipart field '$path'")
    }

  private def renderPrimitive(typeId: TypeId[?], value: Any): Either[String, String] =
    if (value == null) Left("value is null")
    else if (typeId == TypeId.string) Right(value.asInstanceOf[String])
    else if (typeId == TypeId.unit) Right("")
    else if (typeId == TypeId.char) Right(value.asInstanceOf[Char].toString)
    else if (
      typeId == TypeId.boolean || typeId == TypeId.byte || typeId == TypeId.short ||
      typeId == TypeId.int || typeId == TypeId.long || typeId == TypeId.float ||
      typeId == TypeId.double || typeId == TypeId.bigInt || typeId == TypeId.bigDecimal ||
      typeId == TypeId.uuid || typeId == TypeId.instant || typeId == TypeId.localDate ||
      typeId == TypeId.localDateTime || typeId == TypeId.localTime || typeId == TypeId.offsetDateTime ||
      typeId == TypeId.offsetTime || typeId == TypeId.zonedDateTime || typeId == TypeId.duration ||
      typeId == TypeId.period || typeId == TypeId.year || typeId == TypeId.yearMonth ||
      typeId == TypeId.month || typeId == TypeId.monthDay || typeId == TypeId.dayOfWeek ||
      typeId == TypeId.zoneId || typeId == TypeId.zoneOffset || typeId == TypeId.currency
    ) Right(value.toString)
    else Left(s"unsupported text encoding for ${typeId.fullName}")

  private def encodeByteSequence(
    reflect: Reflect[Binding, ?],
    value: Any,
    path: String,
  ): Either[String, List[MultipartPart]] = {
    val bytesEither =
      if (isByteChunk(reflect))
        value match {
          case chunk: Chunk[?] => Right(chunk.asInstanceOf[Chunk[Byte]])
          case _               => Left(s"Expected Chunk[Byte] value at '$path'")
        }
      else if (isByteArray(reflect))
        value match {
          case array: Array[?] => Right(Chunk.fromArray(array.asInstanceOf[Array[Byte]]))
          case _               => Left(s"Expected Array[Byte] value at '$path'")
        }
      else Left(s"Unsupported byte collection schema at '$path': ${reflect.typeId.fullName}")

    bytesEither.map { bytes =>
      List(MultipartPart.Binary(partNameFor(path), bytes, DefaultBinaryContentType))
    }
  }

  private def encodePart(value: Any, path: String): Either[String, List[MultipartPart]] =
    value match {
      case part: MultipartPart => Right(List(withName(part, partNameFor(path))))
      case _                   => Left(s"Expected MultipartPart value at '$path'")
    }

  private def encodeRecord(
    record: Reflect.Record[Binding, Any],
    value: Any,
    prefix: String,
  ): Either[String, List[MultipartPart]] = {
    val deconstructor = record.deconstructor
    val registers     = Registers(deconstructor.usedRegisters)
    deconstructor.deconstruct(registers, RegisterOffset.Zero, value)
    val fields        = record.fields
    val fieldRegs     = record.registers
    val builder       = List.newBuilder[MultipartPart]
    var index         = 0
    var error: String = null

    while (index < fields.length && error == null) {
      val field      = fields(index)
      val fieldPath  = if (prefix.isEmpty) field.name else prefix + "." + field.name
      val fieldValue = fieldRegs(index)
        .asInstanceOf[zio.blocks.schema.binding.Register[Any]]
        .get(
          registers,
          RegisterOffset.Zero,
        )
      encodeReflect(field.value, fieldValue, fieldPath) match {
        case Right(parts)  => builder ++= parts
        case Left(message) => error = message
      }
      index += 1
    }

    if (error != null) Left(error)
    else Right(builder.result())
  }

  private def encodeWrapper(
    wrapper: Reflect.Wrapper[Binding, Any, Any],
    value: Any,
    path: String,
  ): Either[String, List[MultipartPart]] = {
    val binding = wrapper.binding
    try encodeReflect(wrapper.wrapped, binding.unwrap(value), path)
    catch {
      case NonFatal(e) => Left(s"Cannot unwrap multipart field '$path': ${e.getMessage}")
    }
  }

  private def partNameFor(path: String): String =
    if (path.isEmpty) "value" else path

  private def withName(part: MultipartPart, name: String): MultipartPart =
    part match {
      case p: MultipartPart.Simple          => p.copy(name = name)
      case p: MultipartPart.Text            => p.copy(name = name)
      case p: MultipartPart.Binary          => p.copy(name = name)
      case p: MultipartPart.StreamingBinary => p.copy(name = name)
    }
}
