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

import scala.quoted.*
import zio.blocks.combinators.Unions
import zio.blocks.endpoint.{Alternator, AuthType, CodecKind, Endpoint, HttpCodec}
import zio.blocks.mediatype.MediaType
import zio.http.{
  Body,
  Client,
  Handler,
  Headers,
  MultipartForm,
  MultipartLimits,
  QueryParams,
  Request,
  Response,
  ResultType,
  Route,
  URL,
  Version,
}
import zio.http.ResultType._

/**
 * User-facing `.call` and `.implement` syntax over a zio-blocks
 * [[zio.blocks.endpoint.Endpoint]].
 *
 * `import zio.http.endpoint.*` alone brings extensions into scope. The result
 * of `.call` is a real Scala 3 union `Err | Output`, produced by zio-blocks'
 * own [[Unions]] machinery via [[Alternator.fromUnions]].
 *
 * Current, tested behavior (see `.omo/notepads/endpoint-blocks/decisions.md`):
 *   - `.implement`: the handler receives either the complete `Input` value or a
 *     subset of the fields of a case-class `Input`, matched by parameter name
 *     and type. A field typed [[Unused]] may be consumed as `Unused[A]` or as
 *     its unwrapped `A` value. `Request` / `Scope` parameters are injected from
 *     the runtime, route `PathInput` values are threaded from the route's
 *     `RoutePattern` (whole value or case-class field projection), a decoded
 *     auth credential can be taken as a parameter of the auth requirement type,
 *     and any other nominal-typed parameter is a `Context` requirement. The
 *     handler returns `F[Err | Output]`, dispatched across effect types by the
 *     [[EndpointResultHandler]] TC. The endpoint's `auth` codec is enforced on
 *     dispatch. An exact `Input` (or `PathInput`) field-name match takes
 *     precedence over an auth credential of the same type; request the
 *     credential with a parameter name that does not match a field.
 *   - `.unused` markers on case-class `Input` fields drive the four-combination
 *     compile-time warning logic documented on [[Unused]]: plain unused fields
 *     warn, marked unused fields are silent, and marked fields actually
 *     consumed by the handler warn that the marker is stale.
 */
extension [PathInput, Input, Err, Output, Auth <: AuthType](
  endpoint: Endpoint[PathInput, Input, Err, Output, Auth]
) {

  /**
   * Turns this endpoint into a [[Route]] backed by a user-provided handler.
   *
   * The handler may take the complete `Input` value, or (when `Input` is a case
   * class) a subset of its fields matched by parameter name and type. A field
   * typed [[Unused]] may be consumed as `Unused[A]` or as its unwrapped `A`.
   * `Request` / `Scope`, auth credentials, and `Context` requirements can be
   * mixed with input parameters in any order. Route `PathInput` values are
   * threaded from the route's `RoutePattern`: a parameter typed `PathInput`
   * receives the whole extracted value, and a case-class `PathInput` field can
   * be projected by name and type. The handler returns `F[Err | Output]`; this
   * single method (no overloads per effect type) is dispatched by the
   * `resultHandler` TC across all effect types `F[_]` (ZIO, IO, Try, Identity,
   * custom monads).
   *
   * Unconsumed plain `Input` fields emit a compile-time warning, and consumed
   * fields marked with `.unused` emit a warning that the marker is stale (see
   * [[Unused]] for all four combinations). A handler taking the complete
   * `Input` value suppresses per-field warnings.
   */
  transparent inline def implement[F[_]](inline handler: Any)(using
    resultHandler: EndpointResultHandler[F],
    unions: Unions.Unions.WithOut[Err, Output, Err | Output],
  ): Route[Nothing] =
    ${
      EndpointImplementMacro.implementImpl[PathInput, Input, Err, Output, Auth, F](
        'endpoint,
        'handler,
        'resultHandler,
        'unions,
      )
    }

  /**
   * Turns this endpoint into a [[Route]] backed by a streaming handler.
   *
   * The handler has the same parameter classification as [[implement]] (decoded
   * `Input`, `Request`, `Scope`, auth credential, context requirements, and raw
   * `Body` / `Stream[Nothing, Byte]` / `MultipartForm` parameters), but returns
   * `F[Err | Body]` instead of `F[Err | Output]`. Error results are encoded
   * through `endpoint.error`; success bodies are returned directly without
   * materialization, with the status and declared media type of
   * `endpoint.output` (negotiated against the request `Accept` header).
   */
  transparent inline def implementStreaming[F[_]](inline handler: Any)(using
    resultHandler: EndpointResultHandler[F],
    unions: Unions.Unions.WithOut[Err, Body, Err | Body],
  ): Route[Nothing] =
    ${
      EndpointImplementMacro.implementStreamingImpl[PathInput, Input, Err, Output, Auth, F](
        'endpoint,
        'handler,
        'resultHandler,
        'unions,
      )
    }

  /**
   * Invokes this endpoint against `client`, returning the decoded
   * `Err | Output` union.
   *
   * The request is fully rendered from `pathInput` plus `input` via
   * [[EndpointBridge.buildRequest]]: method from the endpoint, path from
   * `RoutePattern.format`, query params, headers, `Content-Type` from the
   * chosen request media type, `Accept` listing the declared response media
   * types, and body bytes. The response is decoded against the error/output
   * codecs using the declared statuses and 2xx range matching, and merged into
   * the union using zio-blocks' [[Unions]] machinery.
   *
   * '''Authentication limitation:''' `.call` does NOT encode the endpoint's
   * `auth` codec into the outgoing request. Credentials must be supplied by the
   * caller, typically by wrapping `client` in a [[zio.http.ClientMiddleware]]
   * or custom [[zio.http.Client]] that injects the required `Authorization` (or
   * custom auth) header/query parameter before forwarding `send`. If the server
   * rejects the request with the endpoint's auth failure response (the
   * configured `unauthorizedStatus` with a challenge or empty body), `.call`
   * throws an [[IllegalArgumentException]] explaining that credentials must be
   * supplied through the client. A typed credential overload is not provided;
   * use [[EndpointBridge.buildRequestPublic]] if you need the rendered request
   * before adding credentials.
   */
  def call(client: Client, pathInput: PathInput, input: Input)(using
    unions: Unions.Unions.WithOut[Err, Output, Err | Output],
  ): Err | Output =
    EndpointBridge.call(endpoint, client, pathInput, input, Alternator.fromUnions(unions))
}

extension [Input, Err, Output, Auth <: AuthType](
  endpoint: Endpoint[Unit, Input, Err, Output, Auth]
) {

  /**
   * Invokes a root-path (no path params) endpoint against `client`, returning
   * the decoded `Err | Output` union. Shorthand for `call(client, (), input)`.
   *
   * Like the path-parameter overload, this method does NOT encode
   * `endpoint.auth`; see that overload's Scaladoc for the client-wrapper
   * credential pattern and the clear error thrown when authentication fails.
   */
  def call(client: Client, input: Input)(using
    unions: Unions.Unions.WithOut[Err, Output, Err | Output],
  ): Err | Output =
    EndpointBridge.call(endpoint, client, (), input, Alternator.fromUnions(unions))
}

/**
 * Server- and client-side bridging between a zio-blocks endpoint and the
 * concrete `zio.http` request/response types. All members are
 * `private[endpoint]` — users only see [[implement]] / [[call]].
 */
private[endpoint] object EndpointBridge {

  /** Realm used in generated `WWW-Authenticate` challenges. */
  private val authRealm: String = "Access to the resource"

  /**
   * Encodes an `Err | Output` union into a [[Response]], separating it back
   * into `Either[Err, Output]` via the [[Alternator]] and selecting the
   * matching error/output codec. Statuses declared by `StatusCodec` nodes win;
   * output defaults to `200 Ok` and error defaults to `400 Bad Request`.
   */
  private def encodeResult[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    result: Err | Output,
    alternator: Alternator.WithOut[Err, Output, Err | Output],
    request: Option[Request],
  ): Response =
    alternator.separate(result) match {
      case Left(err)     =>
        request match {
          case Some(req) => EndpointCodec.encodeErrorResponseForRequest(endpoint.error, err, req)
          case None      => EndpointCodec.encodeErrorResponse(endpoint.error, err)
        }
      case Right(output) =>
        request match {
          case Some(req) => EndpointCodec.encodeResponseForRequest(endpoint.output, output, req)
          case None      => EndpointCodec.encodeResponse(endpoint.output, output)
        }
    }

  def encodeResultPublic[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    result: Err | Output,
    alternator: Alternator.WithOut[Err, Output, Err | Output],
  ): Response =
    encodeResult(endpoint, result, alternator, None)

  def encodeResultPublic[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    result: Err | Output,
    alternator: Alternator.WithOut[Err, Output, Err | Output],
    request: Request,
  ): Response =
    encodeResult(endpoint, result, alternator, Some(request))

  /**
   * Encodes a streaming `Err | Body` result: errors through `endpoint.error`
   * and bodies through [[EndpointCodec.encodeStreamingResponseForRequest]]
   * using `endpoint.output`'s status and declared media types.
   */
  def encodeStreamingResultPublic[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    result: Err | Body,
    alternator: Alternator.WithOut[Err, Body, Err | Body],
    request: Request,
  ): Response =
    alternator.separate(result) match {
      case Left(err)   => EndpointCodec.encodeErrorResponseForRequest(endpoint.error, err, request)
      case Right(body) => EndpointCodec.encodeStreamingResponseForRequest(endpoint.output, body, request)
    }

  /**
   * Enforces the endpoint's auth codec against the request. On success returns
   * the decoded credential (available to the handler as a parameter of the auth
   * requirement type); on failure returns the failure [[Response]] with the
   * endpoint's `unauthorizedStatus` verbatim (including the zio-blocks default
   * `404 NotFound`) and a `WWW-Authenticate` challenge when the scheme is
   * known.
   *
   * `AuthType.Scoped.scopes` is metadata only: this bridge does not enforce
   * scopes, it only decodes the inner credential codec.
   */
  def handleAuth[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    request: Request,
  ): Either[Response, Any] = {
    val auth  = endpoint.auth
    val codec = auth.codec.asInstanceOf[HttpCodec[CodecKind.Request, Any]]
    EndpointCodec.decodeAuth(codec, request) match {
      case Right(credential) => Right(credential)
      case Left(_)           =>
        val base     = Response(status = auth.unauthorizedStatus)
        val response = challengeFor(auth) match {
          case Some(challenge) => base.addHeader("WWW-Authenticate", challenge)
          case None            => base
        }
        Left(response)
    }
  }

  /**
   * Decodes a request input, turning a decode failure into a ready HTTP error
   * response (`415` for unsupported content types, `413` when multipart limits
   * are exceeded, `400` otherwise) carrying the descriptive decode error body.
   */
  def decodeRequestOrResponse[Input](
    codec: HttpCodec[CodecKind.Request, Input],
    request: Request,
  ): Either[Response, Input] =
    EndpointCodec.decodeRequestWithStatus(codec, request) match {
      case Right(value) => Right(value)
      case Left(error)  => Left(Response.text(error.status, error.message))
    }

  /**
   * Validates query/header request codec nodes while skipping body nodes; used
   * when a streaming handler receives the raw request body instead of a decoded
   * schema value.
   */
  def validateRequestWithoutBody[Input](
    codec: HttpCodec[CodecKind.Request, Input],
    request: Request,
  ): Either[Response, Unit] =
    EndpointCodec.validateRequestWithoutBody(codec, request) match {
      case Right(value) => Right(value)
      case Left(error)  => Left(Response.text(error.status, error.message))
    }

  /**
   * Buffers and decodes the request body as `multipart/form-data` under the
   * default limits, mapping multipart failures to HTTP error responses.
   */
  def decodeMultipartRequest(request: Request): Either[Response, MultipartForm] =
    EndpointCodec.decodeMultipartForm(request, MultipartLimits.Default) match {
      case Right(form) => Right(form)
      case Left(error) => Left(Response.text(error.status, error.message))
    }

  private def challengeFor(auth: AuthType): Option[String] = auth match {
    case AuthType.None                      => None
    case AuthType.Basic                     => Some(s"""Basic realm="$authRealm"""")
    case AuthType.Bearer                    => Some(s"""Bearer realm="$authRealm"""")
    case AuthType.Digest                    => Some(s"""Digest realm="$authRealm"""")
    case _: AuthType.Custom[?]              => None
    case withStatus: AuthType.WithStatus[?] => challengeFor(withStatus.authType)
    case scoped: AuthType.Scoped[?]         => challengeFor(scoped.inner)
    case or: AuthType.Or[?, ?, ?]           =>
      (challengeFor(or.left), challengeFor(or.right)) match {
        case (Some(left), Some(right)) => Some(s"$left, $right")
        case (left @ Some(_), None)    => left
        case (None, right)             => right
      }
  }

  /**
   * Server-side dispatch: builds a [[Route]] that enforces auth, decodes
   * requests, runs the user's handler with the route's extracted `PathInput`
   * and the decoded `Input`, and encodes the result back to a [[Response]].
   */
  def implement[PathInput, Input, Err, Output, Auth <: AuthType, F[_]](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    handler: (PathInput, Input) => F[Err | Output],
    resultHandler: EndpointResultHandler[F],
    alternator: Alternator.WithOut[Err, Output, Err | Output],
  ): Route[Any] = {
    val httpHandler: Handler[Any, PathInput] =
      Handler.extracted[Any, PathInput] { (request, _, pathInput, _) =>
        handleAuth(endpoint, request) match {
          case Left(authFailure) => authFailure
          case Right(_)          =>
            decodeRequestOrResponse(endpoint.input, request) match {
              case Left(decodeFailure) => decodeFailure
              case Right(input)        =>
                val userEffect: F[Err | Output] = handler(pathInput, input)
                val unionResult: Err | Output   = resultHandler.run(userEffect)
                encodeResult(endpoint, unionResult, alternator, Some(request))
            }
        }
      }

    Route(endpoint.route, httpHandler)
  }

  /**
   * Server-side dispatch for handlers that do not consume path variables. The
   * route's `PathInput` is still extracted by the `RoutePattern` before
   * dispatch; use the two-argument overload above to receive it.
   */
  def implement[PathInput, Input, Err, Output, Auth <: AuthType, F[_]](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    handler: Input => F[Err | Output],
    resultHandler: EndpointResultHandler[F],
    alternator: Alternator.WithOut[Err, Output, Err | Output],
  ): Route[Any] =
    implement[PathInput, Input, Err, Output, Auth, F](
      endpoint,
      (_: PathInput, input: Input) => handler(input),
      resultHandler,
      alternator,
    )

  /**
   * Client-side dispatch: builds a [[Request]] from `pathInput` plus `input`,
   * sends it, and decodes the response into the `Err | Output` union using the
   * declared statuses, 2xx range matching, and the [[Alternator]].
   *
   * `.call` does NOT encode `endpoint.auth`: credentials must be supplied by
   * the caller via a [[Client]] wrapper or [[zio.http.ClientMiddleware]] that
   * adds the required auth header/query. When the server answers with the
   * endpoint's auth failure response, an [[IllegalArgumentException]] explains
   * the limitation instead of a confusing body-decode failure.
   */
  def call[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    client: Client,
    pathInput: PathInput,
    input: Input,
    alternator: Alternator.WithOut[Err, Output, Err | Output],
  ): Err | Output = {
    val request  = buildRequest(endpoint, pathInput, input)
    val response = client.send(request)
    if (isAuthFailure(endpoint, response))
      throw new IllegalArgumentException(
        "Endpoint requires authentication, but .call does not encode endpoint.auth credentials. " +
          "Supply credentials by wrapping the Client (for example via ClientMiddleware or a custom " +
          "Client that adds the required Authorization/auth header or query parameter in send), " +
          "or build the request with EndpointBridge.buildRequestPublic before adding credentials.",
      )
    decodeResponse(endpoint, response, alternator)
  }

  private def isAuthFailure[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    response: Response,
  ): Boolean = {
    val auth = endpoint.auth
    hasAuth(auth) &&
    response.status == auth.unauthorizedStatus &&
    (response.headers.rawGet("WWW-Authenticate").isDefined || response.body.isEmpty)
  }

  private def hasAuth(auth: AuthType): Boolean =
    auth match {
      case AuthType.None                      => false
      case withStatus: AuthType.WithStatus[?] => hasAuth(withStatus.authType)
      case scoped: AuthType.Scoped[?]         => hasAuth(scoped.inner)
      case _                                  => true
    }

  /**
   * Builds an outgoing [[Request]] from `EndpointCodecWalker.decompose` output:
   * method from the endpoint, path from `RoutePattern.format` (never
   * `URL.root`), query string from the decomposed query params, headers, the
   * `Content-Type` chosen from the request body codec's media types, an
   * `Accept` header listing the declared response media types, and body bytes
   * from the codec walk.
   *
   * A [[java.lang.IllegalArgumentException]] naming the offending param is
   * thrown when the input cannot be decomposed (for example a required query,
   * header, body, or path fragment that fails to render) — the request is never
   * silently sent to the root URL.
   */
  def buildRequestPublic[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    pathInput: PathInput,
    input: Input,
  ): Request =
    buildRequest(endpoint, pathInput, input)

  private def buildRequest[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    pathInput: PathInput,
    input: Input,
  ): Request = {
    val decomposed      = EndpointCodecWalker.decompose(endpoint, pathInput, input) match {
      case Right(value)  => value
      case Left(message) => throw new IllegalArgumentException(message)
    }
    val baseUrl         = URL.fromPath(decomposed.path)
    val url             = decomposed.queryParams.foldLeft(baseUrl) { case (acc, (name, value)) =>
      acc.addQueryParams(QueryParams(name -> value))
    }
    val base            = Request(
      method = endpoint.route.method,
      url = url,
      headers = Headers.empty,
      body = decomposed.body.getOrElse(Body.empty),
      version = Version.`HTTP/1.1`,
    )
    val withHeaders     = decomposed.headers.foldLeft(base) { case (request, (name, value)) =>
      request.addHeader(name, value)
    }
    val withContentType = decomposed.body match {
      case Some(body) => withHeaders.setHeader("Content-Type", body.contentType.render)
      case None       => withHeaders
    }
    withContentType.setHeader("Accept", acceptHeaderFor(endpoint))
  }

  private def acceptHeaderFor[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
  ): String = {
    val outputTypes = EndpointCodec.declaredMediaTypes(endpoint.output)
    val errorTypes  = EndpointCodec.declaredMediaTypes(endpoint.error)
    val base        = if (outputTypes.isEmpty) List(MediaType("application", "json")) else outputTypes
    val combined    = base ++ errorTypes
    val seen        = scala.collection.mutable.LinkedHashSet.empty[String]
    combined.flatMap { mediaType =>
      val key = mediaType.fullType.toLowerCase
      if (seen.add(key)) Some(mediaType.fullType) else None
    }
      .mkString(", ")
  }

  /**
   * Decodes a [[Response]] into the union. A declared output status selects the
   * output codec; otherwise a declared error status selects the error codec;
   * otherwise any 2xx status selects output and every other status selects the
   * error codec. The decoded value is combined into the union via the
   * [[Alternator]].
   */
  private def decodeResponse[PathInput, Input, Err, Output, Auth <: AuthType](
    endpoint: Endpoint[PathInput, Input, Err, Output, Auth],
    response: Response,
    alternator: Alternator.WithOut[Err, Output, Err | Output],
  ): Err | Output = {
    val status         = response.status
    val outputStatuses = EndpointCodec.responseStatuses(endpoint.output).getOrElse(Nil)
    val errorStatuses  = EndpointCodec.responseStatuses(endpoint.error).getOrElse(Nil)
    val isOutput       =
      if (outputStatuses.contains(status)) true
      else if (errorStatuses.contains(status)) false
      else status.isSuccess

    if (isOutput)
      EndpointCodec.decodeResponse(endpoint.output, response) match {
        case Right(output) => alternator.combine(Right(output))
        case Left(message) => throw new RuntimeException(s"Failed to decode endpoint output: $message")
      }
    else
      EndpointCodec.decodeResponse(endpoint.error, response) match {
        case Right(err)    => alternator.combine(Left(err))
        case Left(message) => throw new RuntimeException(s"Failed to decode endpoint error: $message")
      }
  }
}
