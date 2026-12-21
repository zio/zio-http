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

import zio.blocks.chunk.Chunk
import zio.blocks.combinators.Tuples
import zio.blocks.endpoint.{Alternator, CodecKind, HttpCodec}
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.{DynamicValue, PrimitiveValue, Schema}
import zio.http.{Body, ContentType, MultipartError, MultipartForm, MultipartLimits, Request, Response, Status}

/**
 * Internal bridge between a zio-blocks [[HttpCodec]] description and the
 * concrete `zio.http` wire types ([[Request]] / [[Response]] / [[Body]]).
 *
 * zio-blocks' `HttpCodec` is a pure description (schema + declared media types
 * + status nodes); it carries no HTTP encode/decode of its own. This object
 * supplies that, driven by each node's [[Schema]], the codec's declared
 * `mediaTypes`, its declared [[HttpCodec.StatusCodec]] nodes, and the request's
 * `Accept` header for response negotiation.
 *
 * The request side mirrors [[EndpointCodecWalker]]: `Combine` splits through
 * its [[Tuples]] combiner, `Fallback` dispatches through its [[Alternator]]
 * (left first, right on left-failure, so `Fallback(query, Empty)` models an
 * absent optional), `Query` / `Header` parse their wire string back through the
 * node's own schema, and `Body` decodes according to the actual request
 * `Content-Type`. Only JSON media types (`application/json` and
 * `application/\*+json`) and `multipart/form-data` have body codecs here:
 * non-JSON, non-multipart content types fail with a clear error naming both the
 * declared media types and the actual content type rather than silently
 * attempting a JSON decode. Multipart bodies decode through
 * [[MultipartForm.decode]] (honoring `MultipartLimits`) and map to the body
 * schema via [[EndpointMultipartCodec]].
 *
 * The response side renders `Header` nodes onto the real [[Response]] headers,
 * negotiates the body `Content-Type` from the codec's declared `mediaTypes`
 * against the request's `Accept` header, and honors the status declared by
 * `StatusCodec` nodes. A `StatusCodec` in a `Combine` tree contributes its
 * status; two conflicting explicit statuses in one `Combine` tree are an error.
 * `Fallback` encodes the branch selected by its `Alternator`, so each
 * alternative may declare its own status.
 */
private[endpoint] object EndpointCodec {

  /**
   * Error raised while decoding a request, carrying the HTTP status to send.
   */
  final case class RequestDecodeError(status: Status, message: String)

  /** JSON content type used when a codec declares no usable media type. */
  private val jsonContentType: ContentType = ContentType.`application/json`

  /**
   * Decodes a request into the value described by a request-side codec. Returns
   * `Left(message)` when the bytes do not conform to the schema or the actual
   * request content type is unsupported.
   */
  def decodeRequest[A](codec: HttpCodec[CodecKind.Request, A], request: Request): Either[String, A] =
    decodeRequestWithStatus(codec, request).left.map(_.message)

  /**
   * Like [[decodeRequest]], but keeps the HTTP status attached to the failure
   * (`415 Unsupported Media Type` for an unsupported request content type,
   * `413 Payload Too Large` when multipart limits are exceeded, `400 Bad
   * Request` for malformed values).
   */
  private[endpoint] def decodeRequestWithStatus[A](
    codec: HttpCodec[CodecKind.Request, A],
    request: Request,
  ): Either[RequestDecodeError, A] =
    decodeRequestWithStatus(codec, request, MultipartLimits.Default)

  /**
   * Like [[decodeRequestWithStatus]], using `limits` for multipart bodies.
   */
  private[endpoint] def decodeRequestWithStatus[A](
    codec: HttpCodec[CodecKind.Request, A],
    request: Request,
    limits: MultipartLimits,
  ): Either[RequestDecodeError, A] =
    decodeRequestValue(codec, request, limits)

  def decodeHeader[A](header: HttpCodec.Header[CodecKind.Request, A], request: Request): Either[String, A] =
    parseLeaf("header", header.name, header.schema, request.headers.rawGet(header.name).toOption)

  /**
   * Decodes an endpoint's auth codec from the request. Auth codecs are
   * request-side codecs (headers, combinations, fallbacks); this reuses the
   * regular request decoder so custom auth codecs get the same schema-driven
   * extraction.
   */
  def decodeAuth[A](codec: HttpCodec[CodecKind.Request, A], request: Request): Either[String, A] =
    decodeRequest(codec, request)

  /**
   * Encodes a response-side value into an HTTP [[Response]], using the status
   * declared by the codec tree (defaulting to `200 Ok` when none is declared).
   */
  def encodeResponse[A](codec: HttpCodec[CodecKind.Response, A], value: A): Response =
    encodeResponseInternal(codec, value, Status.Ok, None)

  /**
   * Encodes a response-side value into an HTTP [[Response]]. A `Status` third
   * argument is used as the fallback status when the codec declares none; a
   * `Request` third argument negotiates the body media type against its
   * `Accept` header (status still comes from the codec, defaulting to `200
   * Ok`).
   */
  def encodeResponse[A](
    codec: HttpCodec[CodecKind.Response, A],
    value: A,
    statusOrRequest: Status | Request,
  ): Response =
    statusOrRequest match {
      case request: Request => encodeResponseInternal(codec, value, Status.Ok, Some(request))
      case status           => encodeResponseInternal(codec, value, status.asInstanceOf[Status], None)
    }

  /**
   * Encodes a response-side value into an HTTP [[Response]] using the request's
   * `Accept` header to negotiate the body media type.
   */
  def encodeResponseForRequest[A](codec: HttpCodec[CodecKind.Response, A], value: A, request: Request): Response =
    encodeResponseInternal(codec, value, Status.Ok, Some(request))

  /**
   * Encodes a response-side value into an HTTP [[Response]], negotiating the
   * media type against `request`'s `Accept` header and falling back to `status`
   * when the codec declares no status.
   */
  def encodeResponse[A](codec: HttpCodec[CodecKind.Response, A], value: A, status: Status, request: Request): Response =
    encodeResponseInternal(codec, value, status, Some(request))

  /**
   * Encodes an error-side response value, using the status declared by the
   * codec tree or `400 Bad Request` when the codec declares none.
   */
  def encodeErrorResponse[A](codec: HttpCodec[CodecKind.Response, A], value: A): Response =
    encodeResponseInternal(codec, value, Status.BadRequest, None)

  /**
   * Encodes an error-side response value. A `Status` third argument is used as
   * the fallback status when the codec declares none; a `Request` third
   * argument negotiates the body media type against its `Accept` header (status
   * still comes from the codec, defaulting to `400 Bad Request`).
   */
  def encodeErrorResponse[A](
    codec: HttpCodec[CodecKind.Response, A],
    value: A,
    statusOrRequest: Status | Request,
  ): Response =
    statusOrRequest match {
      case request: Request => encodeResponseInternal(codec, value, Status.BadRequest, Some(request))
      case status           => encodeResponseInternal(codec, value, status.asInstanceOf[Status], None)
    }

  /**
   * Encodes an error-side response value, negotiating the media type against
   * `request`'s `Accept` header and defaulting to `400 Bad Request` when the
   * codec declares no status.
   */
  def encodeErrorResponseForRequest[A](
    codec: HttpCodec[CodecKind.Response, A],
    value: A,
    request: Request,
  ): Response =
    encodeResponseInternal(codec, value, Status.BadRequest, Some(request))

  /**
   * Encodes a streaming response body directly, using the status and declared
   * media types of `codec` (negotiated against `request`'s `Accept` header).
   * The body's underlying stream is preserved without materialization.
   */
  def encodeStreamingResponseForRequest[A](
    codec: HttpCodec[CodecKind.Response, A],
    body: Body,
    request: Request,
  ): Response = {
    val status       = statusesOf(codec) match {
      case Right(Nil)           => Status.Ok
      case Right(single :: Nil) => single
      case Right(many)          =>
        throw new IllegalArgumentException(
          s"Cannot encode streaming response: codec declares multiple statuses ${many.mkString(", ")}",
        )
      case Left(message)        => throw new IllegalArgumentException(message)
    }
    val acceptHeader = acceptHeaderOf(request)
    val declared     = declaredMediaTypes(codec)
    val contentType  =
      if (declared.isEmpty) body.contentType
      else ContentType(selectMediaType(Chunk.fromIterable(declared), acceptHeader))
    val streamBody   =
      if (body.contentType == contentType) body
      else Body.fromStream(body.toStream, contentType)
    Response(status, body = streamBody).addHeader("Content-Type", contentType.render)
  }

  /**
   * Validates the query and header parts of a request codec while skipping body
   * nodes, used by streaming handlers that consume the raw request body.
   */
  private[endpoint] def validateRequestWithoutBody[A](
    codec: HttpCodec[CodecKind.Request, A],
    request: Request,
  ): Either[RequestDecodeError, Unit] =
    if (codec == null) Left(RequestDecodeError(Status.BadRequest, "Cannot decode request: codec is null"))
    else
      (codec: HttpCodec[CodecKind.Request, A] @unchecked) match {
        case HttpCodec.Empty                                                     => Right(())
        case _: HttpCodec.Body[CodecKind.Request, ?]                             => Right(())
        case header: HttpCodec.Header[CodecKind.Request, ?] @unchecked           =>
          parseLeaf("header", header.name, header.schema, request.headers.rawGet(header.name).toOption).left
            .map(message => RequestDecodeError(Status.BadRequest, message))
            .map(_ => ())
        case query: HttpCodec.Query[?] @unchecked                                =>
          parseLeaf("query", query.name, query.schema, request.url.queryParams.getFirst(query.name).toOption).left
            .map(message => RequestDecodeError(Status.BadRequest, message))
            .map(_ => ())
        case combine: HttpCodec.Combine[CodecKind.Request, a, b, c] @unchecked   =>
          for {
            _ <- validateRequestWithoutBody(combine.left, request)
            _ <- validateRequestWithoutBody(combine.right, request)
          } yield ()
        case fallback: HttpCodec.Fallback[CodecKind.Request, a, b, c] @unchecked =>
          validateRequestWithoutBody(fallback.left, request) match {
            case Right(_)         => Right(())
            case Left(firstError) =>
              validateRequestWithoutBody(fallback.right, request) match {
                case Right(_)          => Right(())
                case Left(secondError) =>
                  Left(
                    RequestDecodeError(
                      Status.BadRequest,
                      s"Cannot decode request: neither alternative matched (${firstError.message}; ${secondError.message})",
                    ),
                  )
              }
          }
      }

  /**
   * Encodes a client-side input value into a request [[Body]], negotiating the
   * content type from the codec's declared media types (falling back to JSON).
   */
  def encodeRequestBody[A](codec: HttpCodec[CodecKind.Request, A], value: A): Body =
    codec match {
      case HttpCodec.Empty                                    => Body.empty
      case b: HttpCodec.Body[CodecKind.Request, A] @unchecked =>
        encodeBody(b.schema, b.mediaTypes, value)
      case other                                              =>
        encodeBodyFromSchemaRequest(other, value)
    }

  /**
   * Decodes a response into the value described by a response-side codec.
   * Returns `Left(message)` when the bytes do not conform to the schema.
   */
  def decodeResponse[A](codec: HttpCodec[CodecKind.Response, A], response: Response): Either[String, A] =
    decodeResponseValue(codec, response)

  /**
   * Returns the distinct statuses explicitly declared anywhere in a response
   * codec tree. `Fallback` alternatives may declare different statuses (each
   * alternative is a possible response); a `Combine` whose sides declare
   * conflicting statuses is an error.
   */
  private[endpoint] def responseStatuses[A](
    codec: HttpCodec[CodecKind.Response, A],
  ): Either[String, List[Status]] =
    statusesOf(codec)

  /**
   * Returns the declared body media types found in a response codec tree, in
   * declaration order. Used by the client bridge to render the `Accept` header.
   */
  private[endpoint] def declaredMediaTypes[A](codec: HttpCodec[CodecKind.Response, A]): List[MediaType] =
    if (codec == null) Nil
    else
      (codec: HttpCodec[CodecKind.Response, A] @unchecked) match {
        case body: HttpCodec.Body[CodecKind.Response, A] @unchecked               =>
          body.mediaTypes.toList
        case combine: HttpCodec.Combine[CodecKind.Response, a, b, c] @unchecked   =>
          declaredMediaTypes(combine.left) ++ declaredMediaTypes(combine.right)
        case fallback: HttpCodec.Fallback[CodecKind.Response, a, b, c] @unchecked =>
          declaredMediaTypes(fallback.left) ++ declaredMediaTypes(fallback.right)
        case _                                                                    => Nil
      }

  /**
   * Selects one of the codec's declared media types using the request's
   * `Accept` header. Honors quality values, `* / *`, `type/\*`, and
   * `application/\*+json` style suffix wildcards; ties prefer the earlier
   * declared media type, and an absent/unmatched `Accept` falls back to the
   * first declared media type (or `application/json` when none are declared).
   */
  private[endpoint] def selectMediaType(
    mediaTypes: Chunk[MediaType],
    acceptHeader: Option[String],
  ): MediaType = {
    val declared = mediaTypes.toList
    if (declared.isEmpty) jsonContentType.mediaType
    else {
      val ranges = parseAccept(acceptHeader)
      if (ranges.isEmpty) declared.head
      else {
        val scored     = declared.map { declaredType =>
          val best = ranges.flatMap { range =>
            matchSpecificity(declaredType, range.mediaType).map(specificity => (specificity, range.quality))
          }.sortBy { case (specificity, quality) => (-specificity, -quality) }.headOption
          (declaredType, best)
        }
        val acceptable = scored.collect {
          case (declaredType, Some((specificity, quality))) if quality > 0.0 =>
            (declaredType, quality, specificity)
        }
        if (acceptable.isEmpty) declared.head
        else
          acceptable.reduceLeft { (left, right) =>
            if (right._2 > left._2) right
            else if (right._2 == left._2 && right._3 > left._3) right
            else left
          }._1
      }
    }
  }

  private def encodeResponseInternal[A](
    codec: HttpCodec[CodecKind.Response, A],
    value: A,
    defaultStatus: Status,
    request: Option[Request],
  ): Response = {
    val acceptHeader = request.flatMap(acceptHeaderOf)
    encodeResponseValue(codec, value, acceptHeader) match {
      case Right(parts)  =>
        val finalStatus = parts.status.getOrElse(defaultStatus)
        val base        = Response(finalStatus, body = parts.body.getOrElse(Body.empty))
        val withHeaders = parts.headers.foldLeft(base) { case (response, (name, rendered)) =>
          response.addHeader(name, rendered)
        }
        parts.body match {
          case Some(body) if withHeaders.headers.rawGet("Content-Type").isEmpty =>
            withHeaders.addHeader("Content-Type", body.contentType.render)
          case _                                                                =>
            withHeaders
        }
      case Left(message) => throw new IllegalArgumentException(message)
    }
  }

  private final case class ResponseParts(
    headers: Map[String, String],
    body: Option[Body],
    status: Option[Status],
  )

  private val emptyParts: ResponseParts =
    ResponseParts(Map.empty[String, String], None, None)

  private def statusesOf[A](
    codec: HttpCodec[CodecKind.Response, A],
  ): Either[String, List[Status]] =
    if (codec == null) Left("Cannot inspect response codec: codec is null")
    else
      (codec: HttpCodec[CodecKind.Response, A] @unchecked) match {
        case HttpCodec.Empty                                       => Right(Nil)
        case _: HttpCodec.Body[CodecKind.Response, A] @unchecked   => Right(Nil)
        case _: HttpCodec.Header[CodecKind.Response, A] @unchecked => Right(Nil)
        case statusCodec: HttpCodec.StatusCodec                    => Right(statusCodec.status.toOption.toList)
        case combine: HttpCodec.Combine[CodecKind.Response, a, b, c] @unchecked   =>
          for {
            left   <- statusesOf(combine.left)
            right  <- statusesOf(combine.right)
            merged <- mergeCombinedStatuses(left, right)
          } yield merged
        case fallback: HttpCodec.Fallback[CodecKind.Response, a, b, c] @unchecked =>
          for {
            left  <- statusesOf(fallback.left)
            right <- statusesOf(fallback.right)
          } yield (left ++ right).distinct
      }

  private def mergeCombinedStatuses(left: List[Status], right: List[Status]): Either[String, List[Status]] =
    (left, right) match {
      case (Nil, r) => Right(r)
      case (l, Nil) => Right(l)
      case (l, r)   =>
        val merged = (l ++ r).distinct
        if (merged.size > 1)
          Left(
            s"Cannot determine response status: combined codec declares conflicting statuses ${merged.mkString(", ")}",
          )
        else Right(merged)
    }

  private final case class AcceptRange(mediaType: MediaType, quality: Double)

  private def acceptHeaderOf(request: Request): Option[String] = {
    val values = request.headers.rawGetAll("Accept").toList
    if (values.isEmpty) None else Some(values.mkString(","))
  }

  private def parseAccept(header: Option[String]): List[AcceptRange] =
    header.toList.flatMap(_.split(',')).flatMap { raw =>
      val trimmed = raw.trim
      if (trimmed.isEmpty) Nil
      else {
        val segments = trimmed.split(';').map(_.trim)
        val mediaStr = segments.headOption.getOrElse("")
        val quality  = segments.tail.collectFirst {
          case param if param.toLowerCase.startsWith("q=") =>
            try param.substring(2).trim.toDouble
            catch { case _: NumberFormatException => 1.0 }
        }
          .getOrElse(1.0)
        MediaType.parse(mediaStr).toOption.toList.map(mediaType => AcceptRange(mediaType, quality))
      }
    }

  private def matchSpecificity(declared: MediaType, range: MediaType): Option[Int] = {
    val declaredMain = declared.mainType.toLowerCase
    val declaredSub  = declared.subType.toLowerCase
    val rangeMain    = range.mainType.toLowerCase
    val rangeSub     = range.subType.toLowerCase
    if (rangeMain == "*" && rangeSub == "*") Some(1)
    else if (rangeMain == "*" && rangeSub == declaredSub) Some(2)
    else if (rangeMain == declaredMain && rangeSub == "*") Some(2)
    else if (rangeMain == declaredMain && rangeSub == declaredSub) Some(4)
    else if (rangeMain == declaredMain && rangeSub.startsWith("*+") && declaredSub.endsWith(rangeSub.substring(1)))
      Some(3)
    else None
  }

  private def decodeRequestValue[A](
    codec: HttpCodec[CodecKind.Request, A],
    request: Request,
    limits: MultipartLimits,
  ): Either[RequestDecodeError, A] =
    // The match is exhaustive for request-side codecs (`StatusCodec` is
    // response-only); `@unchecked` keeps the exhaustivity checker quiet,
    // with `null` handled explicitly above the match.
    if (codec == null) Left(RequestDecodeError(Status.BadRequest, "Cannot decode request: codec is null"))
    else
      (codec: HttpCodec[CodecKind.Request, A] @unchecked) match {
        case HttpCodec.Empty                                                     => Right(().asInstanceOf[A])
        case body: HttpCodec.Body[CodecKind.Request, A] @unchecked               =>
          decodeRequestBody(body.schema, body.mediaTypes, request, limits)
        case header: HttpCodec.Header[CodecKind.Request, A] @unchecked           =>
          parseLeaf("header", header.name, header.schema, request.headers.rawGet(header.name).toOption).left
            .map(message => RequestDecodeError(Status.BadRequest, message))
        case query: HttpCodec.Query[A] @unchecked                                =>
          parseLeaf("query", query.name, query.schema, request.url.queryParams.getFirst(query.name).toOption).left
            .map(message => RequestDecodeError(Status.BadRequest, message))
        case combine: HttpCodec.Combine[CodecKind.Request, a, b, c] @unchecked   =>
          decodeRequestCombine(combine.left, combine.right, combine.combiner, request, limits)
        case fallback: HttpCodec.Fallback[CodecKind.Request, a, b, c] @unchecked =>
          decodeRequestFallback(fallback.left, fallback.right, fallback.alternator, request, limits)
      }

  private def decodeRequestCombine[A, B, C](
    left: HttpCodec[CodecKind.Request, A],
    right: HttpCodec[CodecKind.Request, B],
    combiner: Tuples.Tuples.WithOut[A, B, C],
    request: Request,
    limits: MultipartLimits,
  ): Either[RequestDecodeError, C] =
    for {
      first  <- decodeRequestValue(left, request, limits)
      second <- decodeRequestValue(right, request, limits)
    } yield combiner.combine(first, second)

  private def decodeRequestFallback[A, B, C](
    left: HttpCodec[CodecKind.Request, A],
    right: HttpCodec[CodecKind.Request, B],
    alternator: Alternator.WithOut[A, B, C],
    request: Request,
    limits: MultipartLimits,
  ): Either[RequestDecodeError, C] =
    decodeRequestValue(left, request, limits) match {
      case Right(first)     => Right(alternator.combine(Left(first): Either[A, B]))
      case Left(firstError) =>
        decodeRequestValue(right, request, limits) match {
          case Right(second)     => Right(alternator.combine(Right(second): Either[A, B]))
          case Left(secondError) =>
            val status =
              if (
                firstError.status == Status.UnsupportedMediaType ||
                secondError.status == Status.UnsupportedMediaType
              ) Status.UnsupportedMediaType
              else Status.BadRequest
            Left(
              RequestDecodeError(
                status,
                s"Cannot decode request: neither alternative matched (${firstError.message}; ${secondError.message})",
              ),
            )
        }
    }

  private def decodeResponseValue[A](
    codec: HttpCodec[CodecKind.Response, A],
    response: Response,
  ): Either[String, A] =
    if (codec == null) Left("Cannot decode response: codec is null")
    else
      (codec: HttpCodec[CodecKind.Response, A] @unchecked) match {
        case HttpCodec.Empty                                                      => Right(().asInstanceOf[A])
        case body: HttpCodec.Body[CodecKind.Response, A] @unchecked               =>
          decodeResponseBody(body.schema, body.mediaTypes, response)
        case header: HttpCodec.Header[CodecKind.Response, A] @unchecked           =>
          parseLeaf("header", header.name, header.schema, response.headers.rawGet(header.name).toOption)
        case _: HttpCodec.StatusCodec                                             =>
          Right(().asInstanceOf[A])
        case combine: HttpCodec.Combine[CodecKind.Response, a, b, c] @unchecked   =>
          decodeResponseCombine(combine.left, combine.right, combine.combiner, response)
        case fallback: HttpCodec.Fallback[CodecKind.Response, a, b, c] @unchecked =>
          decodeResponseFallback(fallback.left, fallback.right, fallback.alternator, response)
      }

  private def decodeResponseCombine[A, B, C](
    left: HttpCodec[CodecKind.Response, A],
    right: HttpCodec[CodecKind.Response, B],
    combiner: Tuples.Tuples.WithOut[A, B, C],
    response: Response,
  ): Either[String, C] =
    for {
      first  <- decodeResponseValue(left, response)
      second <- decodeResponseValue(right, response)
    } yield combiner.combine(first, second)

  private def decodeResponseFallback[A, B, C](
    left: HttpCodec[CodecKind.Response, A],
    right: HttpCodec[CodecKind.Response, B],
    alternator: Alternator.WithOut[A, B, C],
    response: Response,
  ): Either[String, C] = {
    val leftStatuses   = statusesOf(left).getOrElse(Nil)
    val rightStatuses  = statusesOf(right).getOrElse(Nil)
    val rightPreferred = rightStatuses.contains(response.status) && !leftStatuses.contains(response.status)
    if (rightPreferred)
      decodeResponseValue(right, response) match {
        case Right(second)    => Right(alternator.combine(Right(second): Either[A, B]))
        case Left(rightError) =>
          decodeResponseValue(left, response) match {
            case Right(first)    => Right(alternator.combine(Left(first): Either[A, B]))
            case Left(leftError) =>
              Left(s"Cannot decode response: neither alternative matched ($leftError; $rightError)")
          }
      }
    else
      decodeResponseValue(left, response) match {
        case Right(first)    => Right(alternator.combine(Left(first): Either[A, B]))
        case Left(leftError) =>
          decodeResponseValue(right, response) match {
            case Right(second)    => Right(alternator.combine(Right(second): Either[A, B]))
            case Left(rightError) =>
              Left(s"Cannot decode response: neither alternative matched ($leftError; $rightError)")
          }
      }
  }

  private def encodeResponseValue[A](
    codec: HttpCodec[CodecKind.Response, A],
    value: A,
    acceptHeader: Option[String],
  ): Either[String, ResponseParts] =
    if (codec == null) Left("Cannot encode response: codec is null")
    else
      (codec: HttpCodec[CodecKind.Response, A] @unchecked) match {
        case HttpCodec.Empty                                                      => Right(emptyParts)
        case body: HttpCodec.Body[CodecKind.Response, A] @unchecked               =>
          encodeResponseBody(body.schema, body.mediaTypes, value, acceptHeader)
            .map(encoded => emptyParts.copy(body = Some(encoded)))
        case header: HttpCodec.Header[CodecKind.Response, A] @unchecked           =>
          renderResponseHeader(header.name, header.schema, value).map {
            case Some(rendered) => emptyParts.copy(headers = Map(header.name -> rendered))
            case None           => emptyParts
          }
        case statusCodec: HttpCodec.StatusCodec                                   =>
          Right(emptyParts.copy(status = statusCodec.status.toOption))
        case combine: HttpCodec.Combine[CodecKind.Response, a, b, c] @unchecked   =>
          encodeResponseCombine(combine.left, combine.right, combine.combiner, value, acceptHeader)
        case fallback: HttpCodec.Fallback[CodecKind.Response, a, b, c] @unchecked =>
          encodeResponseFallback(fallback.left, fallback.right, fallback.alternator, value, acceptHeader)
      }

  private def encodeResponseCombine[A, B, C](
    left: HttpCodec[CodecKind.Response, A],
    right: HttpCodec[CodecKind.Response, B],
    combiner: Tuples.Tuples.WithOut[A, B, C],
    value: C,
    acceptHeader: Option[String],
  ): Either[String, ResponseParts] =
    for {
      pair   <- splitResponseTuple(combiner, value)
      first  <- encodeResponseValue(left, pair._1, acceptHeader)
      second <- encodeResponseValue(right, pair._2, acceptHeader)
      merged <- first.merge(second)
    } yield merged

  private def splitResponseTuple[A, B, C](
    combiner: Tuples.Tuples.WithOut[A, B, C],
    value: C,
  ): Either[String, (A, B)] =
    try Right(combiner.separate(value))
    catch { case scala.util.control.NonFatal(e) => Left(s"Cannot split combined response: ${e.getMessage}") }

  private def encodeResponseFallback[A, B, C](
    left: HttpCodec[CodecKind.Response, A],
    right: HttpCodec[CodecKind.Response, B],
    alternator: Alternator.WithOut[A, B, C],
    value: C,
    acceptHeader: Option[String],
  ): Either[String, ResponseParts] =
    try
      alternator.separate(value) match {
        case Left(first)   =>
          encodeResponseValue(left, first, acceptHeader).left
            .map(message => s"Fallback (first alternative) failed: $message")
        case Right(second) =>
          encodeResponseValue(right, second, acceptHeader).left
            .map(message => s"Fallback (second alternative) failed: $message")
      }
    catch {
      case scala.util.control.NonFatal(e) => Left(s"Fallback dispatch failed: ${e.getMessage}")
    }

  /**
   * Parses one query/header wire string back through the node's own schema. A
   * missing entry decodes through `Null` first so optional (`Option`) schemas
   * read as absent; anything else is a missing-param error naming the entry.
   */
  private def parseLeaf[A](
    kind: String,
    name: String,
    schema: Schema[A],
    raw: Option[String],
  ): Either[String, A] =
    raw match {
      case Some(rendered) => parseRenderedLeaf(kind, name, schema, rendered)
      case None           =>
        try
          schema.fromDynamicValue(DynamicValue.Null) match {
            case Right(absent) => Right(absent)
            case Left(_)       => Left(s"Missing $kind '$name'")
          }
        catch {
          case scala.util.control.NonFatal(_) => Left(s"Missing $kind '$name'")
        }
    }

  /**
   * Reverse of the walker's `renderLeaf`: the wire holds plain strings, but
   * primitive schemas expect their own [[PrimitiveValue]] shape, so each
   * plausible shape is attempted in turn (plain string first, then boolean /
   * numeric parses). Mirrors exactly what `renderLeaf` can produce.
   */
  private def parseRenderedLeaf[A](
    kind: String,
    name: String,
    schema: Schema[A],
    rendered: String,
  ): Either[String, A] = {
    val candidates = renderedCandidates(rendered)
    var index      = 0
    while (index < candidates.length) {
      try
        schema.fromDynamicValue(candidates(index)) match {
          case Right(parsed) => return Right(parsed)
          case Left(_)       => ()
        }
      catch {
        case scala.util.control.NonFatal(_) => ()
      }
      index += 1
    }
    Left(s"Cannot decode $kind '$name' from '$rendered'")
  }

  private def renderedCandidates(rendered: String): List[DynamicValue] = {
    val builder = List.newBuilder[DynamicValue]
    builder += DynamicValue.string(rendered)
    if (rendered == "true") builder += DynamicValue.Primitive(PrimitiveValue.Boolean(true))
    else if (rendered == "false") builder += DynamicValue.Primitive(PrimitiveValue.Boolean(false))
    try builder += DynamicValue.Primitive(PrimitiveValue.Int(rendered.toInt))
    catch { case _: NumberFormatException => () }
    try builder += DynamicValue.Primitive(PrimitiveValue.Long(rendered.toLong))
    catch { case _: NumberFormatException => () }
    try builder += DynamicValue.Primitive(PrimitiveValue.Double(rendered.toDouble))
    catch { case _: NumberFormatException => () }
    builder.result()
  }

  /**
   * Renders one response header to its wire string through the node's own
   * schema, mirroring the walker's request-side `renderLeaf`: primitives render
   * as their plain value, `None`-shaped values (dynamic `Null`) render as
   * absent so the header is omitted, anything else is a descriptive error.
   */
  private def renderResponseHeader[A](
    name: String,
    schema: Schema[A],
    value: A,
  ): Either[String, Option[String]] =
    try
      schema.toDynamicValue(value) match {
        case DynamicValue.Primitive(PrimitiveValue.String(rendered))             =>
          Right(Some(rendered))
        case DynamicValue.Primitive(single: Product) if single.productArity == 1 =>
          Right(Some(String.valueOf(single.productElement(0))))
        case DynamicValue.Primitive(other)                                       =>
          Left(s"Cannot render response header '$name': unsupported primitive ${other.getClass.getSimpleName}")
        case DynamicValue.Null                                                   =>
          Right(None)
        case other                                                               =>
          Left(
            s"Cannot render response header '$name': expected a primitive value but found " +
              s"${other.getClass.getSimpleName}",
          )
      }
    catch {
      case scala.util.control.NonFatal(e) => Left(s"Cannot render response header '$name': ${e.getMessage}")
    }

  private def encodeResponseBody[A](
    schema: Schema[A],
    mediaTypes: Chunk[MediaType],
    value: A,
    acceptHeader: Option[String],
  ): Either[String, Body] =
    if (EndpointMultipartCodec.shouldEncodeMultipart(schema, mediaTypes, acceptHeader, value))
      EndpointMultipartCodec
        .encodeBody(schema, value)
        .left
        .map(message => s"Cannot encode response body: $message")
    else
      try {
        val bytes = schema.jsonCodec.encode(value)
        Right(Body.fromArray(bytes, contentTypeFor(mediaTypes, acceptHeader)))
      } catch {
        case scala.util.control.NonFatal(e) => Left(s"Cannot encode response body: ${e.getMessage}")
      }

  private def encodeBodyFromSchemaRequest[A](codec: HttpCodec[CodecKind.Request, A], value: A): Body =
    schemaOf(codec) match {
      case Some(schema) => Body.fromArray(schema.jsonCodec.encode(value), jsonContentType)
      case None         => Body.empty
    }

  /**
   * Decodes a request body according to the actual request `Content-Type`:
   *
   *   - JSON-ish (`application/json` or `application/\*+json`) decodes through
   *     the schema's JSON codec.
   *   - `multipart/form-data` decodes through
   *     [[EndpointCodec.decodeMultipartBody]] using [[MultipartForm.decode]]
   *     and [[EndpointMultipartCodec]].
   *   - Any other non-JSON content type fails with `415 Unsupported Media Type`
   *     naming both the declared and actual media types; garbage bytes are
   *     never silently decoded as JSON.
   *   - A body with no `Content-Type` header and the default
   *     `application/octet-stream` body type keeps the legacy in-process JSON
   *     attempt, since it carries no declared content type at all.
   */
  private def decodeRequestBody[A](
    schema: Schema[A],
    mediaTypes: Chunk[MediaType],
    request: Request,
    limits: MultipartLimits,
  ): Either[RequestDecodeError, A] = {
    val headerRaw         = request.headers.rawGet("Content-Type").toOption
    val headerContentType = headerRaw.flatMap(raw => ContentType.parse(raw).toOption)
    val bodyContentType   = request.body.contentType
    val actualContentType =
      if (isJsonMediaType(bodyContentType.mediaType)) bodyContentType
      else headerContentType.getOrElse(bodyContentType)
    val actualMediaType   = actualContentType.mediaType
    val actualLabel       = headerContentType.map(_.mediaType.fullType).getOrElse(actualMediaType.fullType)

    if (isJsonMediaType(actualMediaType))
      decodeJsonRequestBody(schema, mediaTypes, actualMediaType, request.body)
    else if (actualMediaType.mainType.equalsIgnoreCase("multipart"))
      decodeMultipartBody(schema, mediaTypes, actualMediaType, request, limits)
    else if (
      headerRaw.isEmpty &&
      actualMediaType.mainType.equalsIgnoreCase("application") &&
      actualMediaType.subType.equalsIgnoreCase("octet-stream")
    )
      decodeJsonRequestBody(schema, mediaTypes, actualMediaType, request.body)
    else
      Left(
        RequestDecodeError(
          Status.UnsupportedMediaType,
          s"Cannot decode request body: unsupported Content-Type '$actualLabel' " +
            s"(declared media types: ${describeMediaTypes(mediaTypes)}); " +
            s"only JSON media types (application/json, application/*+json) are supported",
        ),
      )
  }

  private def isJsonMediaType(mediaType: MediaType): Boolean = {
    val main = mediaType.mainType.toLowerCase
    val sub  = mediaType.subType.toLowerCase
    main == "application" && (sub == "json" || sub.endsWith("+json"))
  }

  private def decodeJsonRequestBody[A](
    schema: Schema[A],
    mediaTypes: Chunk[MediaType],
    actualMediaType: MediaType,
    body: Body,
  ): Either[RequestDecodeError, A] =
    try
      schema.jsonCodec.decode(body.toArray) match {
        case Right(parsed) => Right(parsed)
        case Left(error)   =>
          Left(
            RequestDecodeError(
              Status.BadRequest,
              s"Cannot decode body as JSON (declared media type: ${describeMediaTypes(mediaTypes)}, " +
                s"actual: ${actualMediaType.fullType}): ${error.getMessage}",
            ),
          )
      }
    catch {
      case scala.util.control.NonFatal(e) =>
        Left(
          RequestDecodeError(
            Status.BadRequest,
            s"Cannot decode body as JSON (declared media type: ${describeMediaTypes(mediaTypes)}, " +
              s"actual: ${actualMediaType.fullType}): ${e.getMessage}",
          ),
        )
    }

  /**
   * Decodes a `request` body as `multipart/form-data`, taking the boundary
   * solely from `request.contentType` and honoring `limits`. Multipart limit
   * violations map to `413 Payload Too Large`; malformed, incomplete or
   * header-invalid bodies and missing boundaries map to `400 Bad Request`.
   */
  private[endpoint] def decodeMultipartForm(
    request: Request,
    limits: MultipartLimits,
  ): Either[RequestDecodeError, MultipartForm] =
    MultipartForm.decode(request, limits) match {
      case Right(form) => Right(form)
      case Left(error) =>
        val status = error match {
          case _: MultipartError.ExceededLimits => Status.PayloadTooLarge
          case _                                => Status.BadRequest
        }
        Left(RequestDecodeError(status, s"Cannot decode multipart request body: ${error.message}"))
    }

  /**
   * Decodes a multipart request body into the schema's value using
   * [[MultipartForm.decode]] and [[EndpointMultipartCodec]].
   */
  private[endpoint] def decodeMultipartBody[A](
    schema: Schema[A],
    mediaTypes: Chunk[MediaType],
    actualMediaType: MediaType,
    request: Request,
    limits: MultipartLimits,
  ): Either[RequestDecodeError, A] =
    if (!EndpointMultipartCodec.isMultipartFormData(actualMediaType))
      Left(
        RequestDecodeError(
          Status.UnsupportedMediaType,
          s"Cannot decode multipart request body (declared media type: ${describeMediaTypes(mediaTypes)}, " +
            s"actual: ${actualMediaType.fullType}): only multipart/form-data is supported",
        ),
      )
    else
      for {
        form  <- decodeMultipartForm(request, limits)
        value <- EndpointMultipartCodec
          .decodeForm(schema, form)
          .left
          .map(message => RequestDecodeError(Status.BadRequest, s"Cannot decode multipart form: $message"))
      } yield value

  private def decodeResponseBody[A](
    schema: Schema[A],
    mediaTypes: Chunk[MediaType],
    response: Response,
  ): Either[String, A] = {
    val actualMediaType = response.contentType.mediaType
    if (EndpointMultipartCodec.isMultipartFormData(actualMediaType)) decodeMultipartResponseBody(schema, response)
    else
      try
        schema.jsonCodec.decode(response.body.toArray) match {
          case Right(parsed) => Right(parsed)
          case Left(error)   =>
            Left(
              s"Cannot decode body as JSON (declared media type: ${describeMediaTypes(mediaTypes)}): " +
                s"${error.getMessage}",
            )
        }
      catch {
        case scala.util.control.NonFatal(e) =>
          Left(
            s"Cannot decode body as JSON (declared media type: ${describeMediaTypes(mediaTypes)}): ${e.getMessage}",
          )
      }
  }

  private def decodeMultipartResponseBody[A](
    schema: Schema[A],
    response: Response,
  ): Either[String, A] =
    response.contentType.boundary.toOption match {
      case None           => Left("Cannot decode multipart response body: Missing multipart boundary")
      case Some(boundary) =>
        MultipartForm.decode(response.body, boundary, MultipartLimits.Default) match {
          case Left(error) => Left(s"Cannot decode multipart response body: ${error.message}")
          case Right(form) =>
            EndpointMultipartCodec
              .decodeForm(schema, form)
              .left
              .map(message => s"Cannot decode multipart response body: $message")
        }
    }

  private def describeMediaTypes(mediaTypes: Chunk[MediaType]): String =
    if (mediaTypes.isEmpty) jsonContentType.mediaType.fullType
    else mediaTypes.map(_.fullType).mkString(",")

  private def encodeBody[A](schema: Schema[A], mediaTypes: Chunk[MediaType], value: A): Body =
    if (EndpointMultipartCodec.shouldEncodeMultipart(schema, mediaTypes, None, value))
      EndpointMultipartCodec.encodeBody(schema, value) match {
        case Right(body)   => body
        case Left(message) => throw new IllegalArgumentException(message)
      }
    else {
      val bytes = schema.jsonCodec.encode(value)
      Body.fromArray(bytes, contentTypeFor(mediaTypes, None))
    }

  /** Extracts the [[Schema]] backing a codec when it is body-shaped. */
  private def schemaOf[K <: CodecKind, A](codec: HttpCodec[K, A]): Option[Schema[A]] =
    codec match {
      case b: HttpCodec.Body[K, A] @unchecked => Some(b.schema)
      case _                                  => None
    }

  private implicit class ResponsePartsOps(private val self: ResponseParts) extends AnyVal {
    def merge(that: ResponseParts): Either[String, ResponseParts] =
      (self.body, that.body) match {
        case (Some(_), Some(_)) =>
          Left("Cannot encode response: codec tree contains more than one body")
        case _                  =>
          (self.status, that.status) match {
            case (Some(leftStatus), Some(rightStatus)) if leftStatus != rightStatus =>
              Left(
                s"Cannot encode response: codec tree declares conflicting statuses " +
                  s"${leftStatus} and ${rightStatus}",
              )
            case statusPair                                                         =>
              val status = statusPair match {
                case (Some(leftStatus), _)  => Some(leftStatus)
                case (_, Some(rightStatus)) => Some(rightStatus)
                case _                      => None
              }
              Right(
                ResponseParts(
                  self.headers ++ that.headers,
                  self.body.orElse(that.body),
                  status,
                ),
              )
          }
      }
  }

  /**
   * Picks a [[ContentType]] from the codec's declared media types, honoring the
   * request `Accept` header when present and falling back to the first declared
   * entry (or `application/json` when none are declared).
   */
  private def contentTypeFor(mediaTypes: Chunk[MediaType], acceptHeader: Option[String]): ContentType =
    ContentType(selectMediaType(mediaTypes, acceptHeader))
}
