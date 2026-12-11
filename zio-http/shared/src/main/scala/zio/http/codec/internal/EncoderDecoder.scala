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

package zio.http.codec.internal

import scala.annotation.tailrec
import scala.util.Try

import zio._

import zio.stream.ZStream

import zio.http.Header.Accept.MediaTypeWithQFactor
import zio.http._
import zio.http.codec._

private[codec] trait EncoderDecoder[-AtomTypes, Value] { self =>

  /** Decodes a value from the parts of a request or response. */
  def decode(config: CodecConfig, url: URL, status: Status, method: Method, headers: Headers, body: Body)(implicit
    trace: Trace,
  ): Task[Value]

  /**
   * Encodes `value` into the parts of a request or response, and passes them to
   * `f`.
   */
  def encodeWith[Z](config: CodecConfig, value: Value, outputTypes: Chunk[MediaTypeWithQFactor])(
    f: (URL, Option[Status], Option[Method], Headers, Body) => Z,
  ): Z

}
private[codec] object EncoderDecoder {

  def apply[AtomTypes, Value](
    httpCodec: HttpCodec[AtomTypes, Value],
  ): EncoderDecoder[AtomTypes, Value] = {
    val flattened = httpCodec.alternatives

    flattened.length match {
      case 0 => Undefined.asInstanceOf[EncoderDecoder[AtomTypes, Value]]
      case 1 => Single(flattened.head._1)
      case _ => Multiple(flattened)
    }
  }

  private final case class Multiple[-AtomTypes, Value](
    httpCodecs: Chunk[(HttpCodec[AtomTypes, Value], HttpCodec.Fallback.Condition)],
  ) extends EncoderDecoder[AtomTypes, Value] {
    val singles = httpCodecs.map { case (httpCodec, condition) => Single(httpCodec) -> condition }

    override def decode(config: CodecConfig, url: URL, status: Status, method: Method, headers: Headers, body: Body)(
      implicit trace: Trace,
    ): Task[Value] = {
      def tryDecode(i: Int, lastError: Cause[Throwable]): Task[Value] = {
        if (i >= singles.length) ZIO.refailCause(lastError)
        else {
          val (codec, condition) = singles(i)

          if (condition.isMissingDataOnly && !HttpCodecError.isMissingDataOnly(lastError))
            tryDecode(i + 1, lastError)
          else
            codec
              .decode(config, url, status, method, headers, body)
              .catchAllCause(cause =>
                if (HttpCodecError.isHttpCodecError(cause)) {
                  tryDecode(i + 1, lastError && cause)
                } else ZIO.refailCause(cause),
              )
        }
      }

      tryDecode(0, Cause.empty)
    }

    override def encodeWith[Z](config: CodecConfig, value: Value, outputTypes: Chunk[MediaTypeWithQFactor])(
      f: (URL, Option[Status], Option[Method], Headers, Body) => Z,
    ): Z = {
      val orderedSingles = if (outputTypes.nonEmpty) {
        val matchingAlternatives = outputTypes.flatMap { acceptedType =>
          singles.filter { case (single, _) => single.matchesMediaType(acceptedType.mediaType) }
        }
        val remaining            = singles.filterNot(s => matchingAlternatives.exists(_._1 eq s._1))
        (matchingAlternatives ++ remaining).distinct
      } else {
        singles
      }

      var i         = 0
      var encoded   = null.asInstanceOf[Z]
      var lastError = null.asInstanceOf[Throwable]

      while (i < orderedSingles.length) {
        val (current, _) = orderedSingles(i)

        try {
          encoded = current.encodeWith(config, value, outputTypes)(f)

          i = orderedSingles.length // break
        } catch {
          case error: HttpCodecError =>
            lastError = error
        }

        i = i + 1
      }

      if (encoded == null) throw lastError
      else encoded
    }
  }

  private object Undefined extends EncoderDecoder[Any, Any] {

    val encodeWithErrorMessage =
      """
        |Trying to encode with Undefined codec. That means that encode was invoked for object of type Nothing - which cannot exist.
        |Verify that middleware and endpoint have proper types or submit bug report at https://github.com/zio/zio-http/issues
    """.stripMargin.trim()

    val decodeErrorMessage =
      """
        |Trying to decode with Undefined codec. That means that decode was invoked for object of type Nothing - which cannot exist.
        |Verify that middleware and endpoint have proper types or submit bug report at https://github.com/zio/zio-http/issues
    """.stripMargin.trim()

    override def encodeWith[Z](
      config: CodecConfig,
      value: Any,
      outputTypes: Chunk[MediaTypeWithQFactor],
    )(f: (zio.http.URL, Option[zio.http.Status], Option[zio.http.Method], zio.http.Headers, zio.http.Body) => Z): Z = {
      throw new IllegalStateException(encodeWithErrorMessage)
    }

    override def decode(
      config: CodecConfig,
      url: zio.http.URL,
      status: zio.http.Status,
      method: zio.http.Method,
      headers: zio.http.Headers,
      body: zio.http.Body,
    )(implicit trace: zio.Trace): zio.Task[Any] = {
      ZIO.fail(new IllegalStateException(decodeErrorMessage))
    }
  }

  private final case class Single[-AtomTypes, Value](
    httpCodec: HttpCodec[AtomTypes, Value],
  ) extends EncoderDecoder[AtomTypes, Value] {
    private val constructor   = Mechanic.makeConstructor(httpCodec)
    private val deconstructor = Mechanic.makeDeconstructor(httpCodec)

    private val flattened: AtomizedCodecs = AtomizedCodecs.flatten(httpCodec)

    implicit val trace: Trace     = Trace.empty
    private lazy val formBoundary = Boundary("----zio-http-boundary-D4792A5C-93E0-43B5-9A1F-48E38FDE5714")
    private lazy val indexByName  = flattened.content.zipWithIndex.map { case (codec, idx) =>
      codec.name.getOrElse("field" + idx.toString) -> idx
    }.toMap
    private lazy val nameByIndex  = indexByName.map(_.swap)

    def matchesMediaType(mediaType: MediaType): Boolean =
      flattened.content.headOption.exists {
        case BodyCodec.Single(codec, _) => codec.lookup(mediaType).isDefined
        case BodyCodec.Empty            => false
        case _: BodyCodec.Multiple[_]   => false
      }

    override def decode(config: CodecConfig, url: URL, status: Status, method: Method, headers: Headers, body: Body)(
      implicit trace: Trace,
    ): Task[Value] = ZIO.suspendSucceed {
      val inputsBuilder = flattened.makeInputsBuilder()

      decodePaths(url.path, inputsBuilder.path)
      decodeQuery(config, url.queryParams, inputsBuilder.query)
      decodeStatus(status, inputsBuilder.status)
      decodeMethod(method, inputsBuilder.method)
      decodeHeaders(headers, inputsBuilder.header)
      decodeBody(config, headers, body, inputsBuilder.content).as(constructor(inputsBuilder))
    }

    override def encodeWith[Z](config: CodecConfig, value: Value, outputTypes: Chunk[MediaTypeWithQFactor])(
      f: (URL, Option[Status], Option[Method], Headers, Body) => Z,
    ): Z = {
      val inputs = deconstructor(value)

      val path               = encodePath(inputs.path)
      val query              = encodeQuery(config, inputs.query)
      val status             = encodeStatus(inputs.status)
      val method             = encodeMethod(inputs.method)
      val headers            = encodeHeaders(inputs.header)
      def contentTypeHeaders = encodeContentType(inputs.content, outputTypes)
      val body               = encodeBody(config, inputs.content, outputTypes)

      val headers0 = if (headers.contains("content-type")) headers else headers ++ contentTypeHeaders
      f(URL(path, queryParams = query), status, method, headers0, body)
    }

    private def genericDecode[A, Codec](
      a: A,
      codecs: Chunk[Codec],
      inputs: Array[Any],
      decode: (Codec, A) => Any,
    ): Unit = {
      for (i <- 0 until inputs.length) {
        val codec = codecs(i)
        inputs(i) = decode(codec, a)
      }
    }

    private def decodePaths(path: Path, inputs: Array[Any]): Unit =
      genericDecode[Path, PathCodec[_]](
        path,
        flattened.path,
        inputs,
        (codec, path) => {
          codec.erase.decode(path) match {
            case Left(error)  => throw HttpCodecError.MalformedPath(path, codec, error)
            case Right(value) => value
          }
        },
      )

    private def decodeQuery(config: CodecConfig, queryParams: QueryParams, inputs: Array[Any]): Unit =
      genericDecode[QueryParams, HttpCodec.Query[_]](
        queryParams,
        flattened.query,
        inputs,
        (codec, queryParams) => codec.erase.codec.decode(queryParams),
      )

    private def decodeHeaders(headers: Headers, inputs: Array[Any]): Unit =
      genericDecode[Headers, HttpCodec.Header[_]](
        headers,
        flattened.header,
        inputs,
        (codec, headers) => codec.headerType.fromHeadersUnsafe(headers),
      )

    private def decodeStatus(status: Status, inputs: Array[Any]): Unit =
      genericDecode[Status, SimpleCodec[Status, _]](
        status,
        flattened.status,
        inputs,
        (codec, status) =>
          codec match {
            case SimpleCodec.Specified(expected) if expected != status =>
              throw HttpCodecError.MalformedStatus(expected, status)
            case _: SimpleCodec.Unspecified[_]                         => status
            case _                                                     => ()
          },
      )

    private def decodeMethod(method: Method, inputs: Array[Any]): Unit =
      genericDecode[Method, SimpleCodec[Method, _]](
        method,
        flattened.method,
        inputs,
        (codec, method) =>
          codec match {
            case SimpleCodec.Specified(expected) if expected != method =>
              throw HttpCodecError.MalformedMethod(expected, method)
            case _: SimpleCodec.Unspecified[_]                         => method
            case _                                                     => ()
          },
      )

    private def decodeBody(config: CodecConfig, headers: Headers, body: Body, inputs: Array[Any])(implicit
      trace: Trace,
    ): Task[Unit] = {
      // The body's content type is authoritative, but in-process requests may
      // carry the Content-Type header without it being copied to the body.
      val contentType =
        body.contentType.orElse(headers.header(Header.ContentType).map(Body.ContentType.fromHeader))

      // Any multipart subtype uses the same boundary-delimited framing.
      val isMultiPart = contentType.exists(_.mediaType.mainType.equalsIgnoreCase("multipart"))
      val isFormData  =
        contentType.exists(contentType => MediaType.multipart.`form-data`.matches(contentType.mediaType, true))

      // With several declared inputs, every multipart subtype has always been
      // decoded as a form. A single input only uses form decoding for
      // multipart/form-data; other multipart types, such as
      // multipart/byteranges responses, stay raw bodies.
      val decodeAsForm = isMultiPart && inputs.nonEmpty && (inputs.length > 1 || isFormData)

      if (decodeAsForm) {
        body match {
          case Body.ErrorBody(cause) =>
            val error = cause.squash
            ZIO.fail(
              HttpCodecError.MalformedBody(
                s"Failed to read multipart body: ${Option(error.getMessage).getOrElse(error.toString)}",
                Some(error),
              ),
            )
          case _                     =>
            // Attach the resolved content type so a header-only Content-Type
            // can supply the boundary to the multipart parser. Some bodies,
            // such as Body.empty, ignore the attachment, so check the boundary
            // on the body that will actually be parsed.
            val multipartBody = contentType.fold(body)(body.contentType)
            if (contentType.flatMap(_.boundary).isEmpty) {
              ZIO.fail(HttpCodecError.MalformedBody("Multipart body is missing a boundary in its Content-Type"))
            } else
              multipartBody.boundary match {
                case Some(_) =>
                  val form = multipartBody.asMultipartFormStream
                  flattened.content match {
                    case Chunk(codec: BodyCodec.Multiple[_]) if inputs.length == 1 =>
                      inputs(0) = decodeStreamingField(
                        form,
                        codec.asInstanceOf[BodyCodec.Multiple[Any]],
                        nameByIndex(0),
                        config,
                      )
                      ZIO.unit
                    case _                                                         =>
                      decodeForm(form, inputs, config) *> check(inputs)
                  }
                case None    =>
                  if (body.isEmpty)
                    ZIO.fail(HttpCodecError.MalformedBody("Multipart body is empty"))
                  else
                    ZIO.fail(
                      HttpCodecError.MalformedBody("Multipart body is missing a boundary in its Content-Type"),
                    )
              }
        }
      } else if (inputs.length <= 1) {
        val codecs = flattened.content

        // noinspection SimplifyUnlessInspection
        if (codecs.isEmpty) ZIO.unit
        else {
          val codec = codecs.head
          codec
            .decodeFromBody(body, config)
            .mapBoth(
              { err => HttpCodecError.MalformedBody(err.getMessage, Some(err)) },
              result => inputs(0) = result,
            )
        }
      } else {
        ZIO.fail(
          HttpCodecError.MalformedBody(
            s"Expected a multipart body with ${inputs.length} parts, but found ${contentType.fold("no Content-Type")(_.mediaType.fullType)}",
          ),
        )
      }
    }

    private def decodeForm(
      form: Task[StreamingForm],
      inputs: Array[Any],
      config: CodecConfig,
    ): ZIO[Any, Throwable, Unit] =
      form
        .flatMap(_.collectAll)
        .catchAllCause(cause => normalizedFailure("Failed to parse multipart/form-data body", cause))
        .flatMap { collectedForm =>
          ZIO.foreachDiscard(collectedForm.formData) { field =>
            indexByName.get(field.name) match {
              case None    =>
                ZIO.fail(HttpCodecError.MalformedBody(s"Unexpected multipart/form-data field: ${field.name}"))
              case Some(i) =>
                val codec = flattened.content(i).erase
                codec
                  .decodeFromField(field, config)
                  .catchAllCause(cause =>
                    normalizedFailure(s"Failed to decode multipart/form-data field '${field.name}'", cause),
                  )
                  .flatMap(decoded => ZIO.attempt { inputs(i) = decoded })
            }
          }
        }

    /**
     * Decodes a single streaming multipart input without collecting the part in
     * memory. The returned stream parses the form lazily when it is consumed;
     * the form's source is only read as fast as the consumer pulls bytes.
     */
    private def decodeStreamingField(
      form: Task[StreamingForm],
      codec: BodyCodec.Multiple[Any],
      fieldName: String,
      config: CodecConfig,
    ): ZStream[Any, Nothing, Any] =
      ZStream.unwrap {
        for {
          streamingForm <- form.catchAllCause { cause =>
            if (cause.isInterruptedOnly) ZIO.failCause(cause.asInstanceOf[Cause[Nothing]])
            else ZIO.die(normalizeFormCause("Failed to decode streaming multipart/form-data body", cause))
          }
          found         <- Ref.make(false)
        } yield {
          val fields  = streamingForm.fields.flatMap { field =>
            if (field.name == fieldName)
              ZStream.fromZIO(found.set(true)).flatMap { _ =>
                ZStream.fromZIO(codec.decodeFromField(field, config)).flatMap(identity)
              }
            else
              ZStream.fail(
                HttpCodecError.MalformedBody(s"Unexpected multipart/form-data field: ${field.name}"),
              )
          }
          val missing = ZStream.fromZIO(found.get).flatMap { isFound =>
            if (isFound) ZStream.empty
            else
              ZStream.fail(
                HttpCodecError.MalformedBody(s"Missing multipart/form-data field: $fieldName"),
              )
          }
          (fields ++ missing).mapErrorCause { cause =>
            if (cause.isInterruptedOnly) cause.asInstanceOf[Cause[Nothing]]
            else Cause.die(normalizeFormCause("Failed to decode streaming multipart/form-data body", cause))
          }
        }
      }

    private def normalizedFailure(message: String, cause: Cause[Throwable]): ZIO[Any, Throwable, Nothing] =
      if (cause.isInterruptedOnly) ZIO.failCause(cause)
      else ZIO.fail(normalizeFormCause(message, cause))

    private def normalizeFormCause(message: String, cause: Cause[Throwable]): HttpCodecError = {
      val error = cause.failureOption
        .orElse(cause.defects.headOption)
        .getOrElse(cause.squash)
      normalizeFormError(message, error)
    }

    private def normalizeFormError(message: String, error: Throwable): HttpCodecError =
      error match {
        case e: HttpCodecError                                      => e
        case FormDecodingError.FormDecodingException(decodingError) =>
          HttpCodecError.MalformedBody(s"$message: ${decodingError.message}", Some(error))
        case e: FormDecodingError                                   =>
          HttpCodecError.MalformedBody(s"$message: ${e.message}", Some(error))
        case e                                                      =>
          val details = Option(e.getMessage).getOrElse(e.toString)
          HttpCodecError.MalformedBody(s"$message: $details", Some(error))
      }

    private def check(inputs: Array[Any]): ZIO[Any, Throwable, Unit] =
      ZIO.attempt {
        for (i <- 0 until inputs.length) {
          if (inputs(i) == null)
            throw HttpCodecError.MalformedBody(
              s"Missing multipart/form-data field (${Try(nameByIndex(i))})",
            )
        }
      }

    private def genericEncode[A, Codec](
      codecs: Chunk[Codec],
      inputs: Array[Any],
      init: A,
      encoding: (Codec, Any, A) => A,
    ): A = {
      var res = init
      for (i <- 0 until inputs.length) {
        val codec = codecs(i)
        val input = inputs(i)
        res = encoding(codec, input, res)
      }
      res
    }

    private def simpleEncode[A](codecs: Chunk[SimpleCodec[A, _]], inputs: Array[Any]): Option[A] =
      codecs.headOption.map { codec =>
        codec match {
          case _: SimpleCodec.Unspecified[_] => inputs(0).asInstanceOf[A]
          case SimpleCodec.Specified(elem)   => elem
        }
      }

    private def encodePath(inputs: Array[Any]): Path =
      genericEncode[Path, PathCodec[_]](
        flattened.path,
        inputs,
        Path.empty,
        (codec, a, acc) => {
          val encoded = codec.erase.encode(a) match {
            case Left(error)  =>
              throw HttpCodecError.MalformedPath(acc, codec, error)
            case Right(value) => value
          }
          acc ++ encoded
        },
      )

    private def encodeQuery(config: CodecConfig, inputs: Array[Any]): QueryParams =
      genericEncode[QueryParams, HttpCodec.Query[_]](
        flattened.query,
        inputs,
        QueryParams.empty,
        (codec, input, queryParams) => codec.erase.codec.encode(input, queryParams),
      )

    private def encodeHeaders(inputs: Array[Any]): Headers =
      genericEncode[Headers, HttpCodec.Header[_]](
        flattened.header,
        inputs,
        Headers.empty,
        (codec, input, headers) => headers ++ codec.erase.headerType.toHeaders(input),
      )

    private def encodeStatus(inputs: Array[Any]): Option[Status] =
      simpleEncode(flattened.status, inputs)

    private def encodeMethod(inputs: Array[Any]): Option[Method] =
      simpleEncode(flattened.method, inputs)

    private def encodeBody(config: CodecConfig, inputs: Array[Any], outputTypes: Chunk[MediaTypeWithQFactor]): Body =
      inputs.length match {
        case 0 =>
          Body.empty
        case 1 =>
          val bodyCodec = flattened.content(0)
          bodyCodec.erase.encodeToBody(inputs(0), outputTypes, config)
        case _ =>
          Body.fromMultipartForm(encodeMultipartFormData(inputs, outputTypes, config), formBoundary)

      }

    private def encodeMultipartFormData(
      inputs: Array[Any],
      outputTypes: Chunk[MediaTypeWithQFactor],
      config: CodecConfig,
    ): Form = {
      val formFields = flattened.content.zipWithIndex.map { case (bodyCodec, idx) =>
        val input = inputs(idx)
        val name  = nameByIndex(idx)
        bodyCodec.erase.encodeToField(input, outputTypes, name, config)
      }

      Form(formFields: _*)
    }

    private def encodeContentType(inputs: Array[Any], outputTypes: Chunk[MediaTypeWithQFactor]): Headers =
      inputs.length match {
        case 0 =>
          Headers.empty
        case 1 =>
          val mediaType = flattened
            .content(0)
            .mediaType(outputTypes)
            .getOrElse(throw HttpCodecError.CustomError("InvalidHttpContentCodec", "No codecs found."))
          Headers(Header.ContentType(mediaType))
        case _ =>
          Headers(Header.ContentType(MediaType.multipart.`form-data`))
      }
  }
}
