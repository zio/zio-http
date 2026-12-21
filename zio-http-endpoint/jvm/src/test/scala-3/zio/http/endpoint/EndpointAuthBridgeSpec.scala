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

import zio.test.*
import zio.http.testkit.InProcessDispatcher

import zio.blocks.combinators.Eithers
import zio.blocks.context.Context
import zio.blocks.docs.Doc
import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, RoutePattern}
import zio.blocks.schema.Schema
import zio.http.{Client, Header, Headers, Method, Path, Request, Response, Status, URL, Version}

object EndpointAuthBridgeSpec extends ZIOSpecDefault {

  final case class Greeter(prefix: String)

  private val stringBody: HttpCodec[CodecKind.Request, String] =
    HttpCodec.requestBody(Schema[String])

  private val intBody: HttpCodec[CodecKind.Request, Int] =
    HttpCodec.requestBody(Schema[Int])

  private val basicEndpoint =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "basic"),
      stringBody,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.Basic,
      Doc.empty,
    )

  private val basicRoute = basicEndpoint.implement[EndpointResultHandler.Id] {
    (name: String, basic: Header.Authorization.Basic) =>
      s"$name:${basic.username}"
  }

  private val basicUnauthorizedEndpoint = basicEndpoint.unauthorizedStatus(Status.Unauthorized)

  private val basicUnauthorizedRoute = basicUnauthorizedEndpoint.implement[EndpointResultHandler.Id] {
    (name: String, basic: Header.Authorization.Basic) =>
      s"$name:${basic.username}"
  }

  private val bearerEndpoint =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "bearer"),
      stringBody,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.WithStatus(AuthType.Bearer, Status.Unauthorized),
      Doc.empty,
    )

  private val bearerRoute = bearerEndpoint.implement[EndpointResultHandler.Id] {
    (name: String, bearer: Header.Authorization.Bearer) =>
      s"$name:${bearer.token}"
  }

  private val customAuth = AuthType.Custom(HttpCodec.requestHeader[String]("X-API-Key", Schema[String]))

  private val customEndpoint: Endpoint[Unit, Int, Int, String, AuthType.WithStatus[String]] =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "custom"),
      intBody,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.WithStatus(customAuth, Status.Unauthorized),
      Doc.empty,
    )

  private val customRoute = customEndpoint.implement[EndpointResultHandler.Id] { (n: Int, apiKey: String) =>
    s"$apiKey:${n + 1}"
  }

  private val customRefinementBase: Endpoint[Unit, Int, Int, String, AuthType.Custom[String]] =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "custom-refinement"),
      intBody,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      customAuth,
      Doc.empty,
    )

  private val customRefinementEndpoint: Endpoint[
    Unit,
    Int,
    Int,
    String,
    AuthType { type ClientRequirement = String },
  ] =
    customRefinementBase.unauthorizedStatus(Status.Unauthorized)

  private val customRefinementRoute = customRefinementEndpoint.implement[EndpointResultHandler.Id] {
    (n: Int, apiKey: String) =>
      s"$apiKey:${n + 2}"
  }

  private def eitherEithers[L, R]: Eithers.Eithers.WithOut[L, R, Either[L, R]] =
    new Eithers.Eithers[L, R] {
      type Out = Either[L, R]
      def combine(either: Either[L, R]): Out = either
      def separate(out: Out): Either[L, R]   = out
    }

  private val orAlternator: Eithers.Eithers.WithOut[Header.Authorization.Basic, Header.Authorization.Bearer, Either[
    Header.Authorization.Basic,
    Header.Authorization.Bearer,
  ]] =
    eitherEithers[Header.Authorization.Basic, Header.Authorization.Bearer]

  private val orAuth: AuthType.WithStatus[Either[Header.Authorization.Basic, Header.Authorization.Bearer]] =
    AuthType.WithStatus(
      AuthType.Or(AuthType.Basic, AuthType.Bearer, orAlternator),
      Status.Unauthorized,
    )

  private val orEndpoint: Endpoint[
    Unit,
    String,
    Int,
    String,
    AuthType.WithStatus[Either[Header.Authorization.Basic, Header.Authorization.Bearer]],
  ] =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "or"),
      stringBody,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      orAuth,
      Doc.empty,
    )

  private val orRoute = orEndpoint.implement[EndpointResultHandler.Id] {
    (name: String, credential: Either[Header.Authorization.Basic, Header.Authorization.Bearer]) =>
      credential match {
        case Left(basic)   => s"$name:basic:${basic.username}"
        case Right(bearer) => s"$name:bearer:${bearer.token}"
      }
  }

  private val scopedAuth = AuthType.Scoped(
    AuthType.WithStatus(AuthType.Bearer, Status.Unauthorized),
    List("read", "write"),
  )

  private val scopedEndpoint =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "scoped"),
      stringBody,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      scopedAuth,
      Doc.empty,
    )

  private val scopedRoute = scopedEndpoint.implement[EndpointResultHandler.Id] {
    (name: String, bearer: Header.Authorization.Bearer) =>
      s"$name:scoped:${bearer.token}"
  }

  private val contextAuthEndpoint =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "context-auth"),
      stringBody,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.Basic,
      Doc.empty,
    )

  private val contextAuthRoute = contextAuthEndpoint.implement[EndpointResultHandler.Id] {
    (name: String, basic: Header.Authorization.Basic, greeter: Greeter) =>
      s"${greeter.prefix}:$name:${basic.username}"
  }

  final case class ApiKeyInput(apiKey: String) derives Schema

  private val customShadowEndpoint: Endpoint[Unit, ApiKeyInput, Int, String, AuthType.WithStatus[String]] =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "custom-shadow"),
      HttpCodec.requestBody(Schema[ApiKeyInput]),
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.WithStatus(customAuth, Status.Unauthorized),
      Doc.empty,
    )

  private val customShadowFieldRoute = customShadowEndpoint.implement[EndpointResultHandler.Id] { (apiKey: String) =>
    apiKey
  }

  private val customShadowBothRoute = customShadowEndpoint.implement[EndpointResultHandler.Id] {
    (apiKey: String, credential: String) => s"$apiKey:$credential"
  }

  private def customShadowRequest(header: Boolean): Request =
    Request(
      method = Method.POST,
      url = URL.fromPath(Path.root / "custom-shadow"),
      headers =
        if (header) Headers.empty.add("X-API-Key", "from-header")
        else Headers.empty,
      body = EndpointCodec.encodeRequestBody(customShadowEndpoint.input, ApiKeyInput("from-body")),
      version = Version.`HTTP/1.1`,
    )

  private def requestFor[P, I, E, O, A <: AuthType](
    endpoint: Endpoint[P, I, E, O, A],
    pathInput: P,
    input: I,
    headers: Headers = Headers.empty,
  ): Request =
    EndpointBridge.buildRequestPublic(endpoint, pathInput, input).addHeaders(headers)

  private def headerAuth(header: Header): Headers =
    Headers.empty.add(header)

  private def injectingClient(client: Client, headers: Headers): Client =
    new Client {
      def send(request: Request): Response =
        client.send(request.addHeaders(headers))
    }

  def spec = suite("EndpointAuthBridge")(
    test("Basic: default unauthorizedStatus is honored verbatim as 404 NotFound with a Basic challenge") {
      val request  = requestFor(basicEndpoint, (), "world")
      val response = InProcessDispatcher.dispatch(basicRoute, request)
      assertTrue(
        response.status == Status.NotFound,
        response.headers.rawGet("WWW-Authenticate").toOption.exists(_.contains("Basic")),
      )
    },
    test("Basic: with unauthorizedStatus(Unauthorized) returns 401 with challenge and decoded credential") {
      val request  = requestFor(
        basicUnauthorizedEndpoint,
        (),
        "world",
        headerAuth(Header.Authorization.Basic("alice", "secret")),
      )
      val response = InProcessDispatcher.dispatch(basicUnauthorizedRoute, request)
      val failed   =
        InProcessDispatcher.dispatch(basicUnauthorizedRoute, requestFor(basicUnauthorizedEndpoint, (), "world"))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(basicUnauthorizedEndpoint.output, response) == Right("world:alice"),
        failed.status == Status.Unauthorized,
        failed.headers.rawGet("WWW-Authenticate").toOption.exists(_.contains("Basic")),
      )
    },
    test("Basic: wrong scheme is rejected with the auth failure response") {
      val request  = requestFor(
        basicEndpoint,
        (),
        "world",
        headerAuth(Header.Authorization.Bearer("not-basic")),
      )
      val response = InProcessDispatcher.dispatch(basicRoute, request)
      assertTrue(
        response.status == Status.NotFound,
        response.headers.rawGet("WWW-Authenticate").toOption.exists(_.contains("Basic")),
      )
    },
    test("Bearer: WithStatus(Unauthorized) enforces Bearer extraction and injects the token") {
      val request  = requestFor(
        bearerEndpoint,
        (),
        "world",
        headerAuth(Header.Authorization.Bearer("token-123")),
      )
      val response = InProcessDispatcher.dispatch(bearerRoute, request)
      val failed   = InProcessDispatcher.dispatch(bearerRoute, requestFor(bearerEndpoint, (), "world"))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(bearerEndpoint.output, response) == Right("world:token-123"),
        failed.status == Status.Unauthorized,
        failed.headers.rawGet("WWW-Authenticate").toOption.exists(_.contains("Bearer")),
      )
    },
    test("Custom: enforces the custom codec and injects its decoded value without a WWW-Authenticate challenge") {
      val request  = requestFor(
        customEndpoint,
        (),
        4,
        Headers.empty.add("X-API-Key", "secret-key"),
      )
      val response = InProcessDispatcher.dispatch(customRoute, request)
      val failed   = InProcessDispatcher.dispatch(customRoute, requestFor(customEndpoint, (), 4))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(customEndpoint.output, response) == Right("secret-key:5"),
        failed.status == Status.Unauthorized,
        failed.headers.rawGet("WWW-Authenticate").toOption.isEmpty,
      )
    },
    test("Custom refinement type from unauthorizedStatus injects the decoded credential") {
      val request  = requestFor(
        customRefinementEndpoint,
        (),
        4,
        Headers.empty.add("X-API-Key", "secret-key"),
      )
      val response = InProcessDispatcher.dispatch(customRefinementRoute, request)
      val failed   = InProcessDispatcher.dispatch(customRefinementRoute, requestFor(customRefinementEndpoint, (), 4))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(customRefinementEndpoint.output, response) == Right("secret-key:6"),
        failed.status == Status.Unauthorized,
      )
    },
    test("Or: accepts either scheme, injects the combined credential, and advertises both challenges") {
      val basicRequest   = requestFor(
        orEndpoint,
        (),
        "world",
        headerAuth(Header.Authorization.Basic("alice", "secret")),
      )
      val bearerRequest  = requestFor(
        orEndpoint,
        (),
        "world",
        headerAuth(Header.Authorization.Bearer("token-123")),
      )
      val basicResponse  = InProcessDispatcher.dispatch(orRoute, basicRequest)
      val bearerResponse = InProcessDispatcher.dispatch(orRoute, bearerRequest)
      val failed         = InProcessDispatcher.dispatch(orRoute, requestFor(orEndpoint, (), "world"))
      assertTrue(
        basicResponse.status == Status.Ok,
        EndpointCodec.decodeResponse(orEndpoint.output, basicResponse) == Right("world:basic:alice"),
        bearerResponse.status == Status.Ok,
        EndpointCodec.decodeResponse(orEndpoint.output, bearerResponse) == Right("world:bearer:token-123"),
        failed.status == Status.Unauthorized,
        failed.headers.rawGet("WWW-Authenticate").toOption.exists(_.contains("Basic")),
        failed.headers.rawGet("WWW-Authenticate").toOption.exists(_.contains("Bearer")),
      )
    },
    test("Scoped: enforces inner Bearer credential and does not enforce scopes metadata") {
      val request  = requestFor(
        scopedEndpoint,
        (),
        "world",
        headerAuth(Header.Authorization.Bearer("token-123")),
      )
      val response = InProcessDispatcher.dispatch(scopedRoute, request)
      val failed   = InProcessDispatcher.dispatch(scopedRoute, requestFor(scopedEndpoint, (), "world"))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(scopedEndpoint.output, response) == Right("world:scoped:token-123"),
        failed.status == Status.Unauthorized,
        failed.headers.rawGet("WWW-Authenticate").toOption.exists(_.contains("Bearer")),
      )
    },
    test("auth credential injection coexists with a Context-resolved handler parameter") {
      val request  = requestFor(
        contextAuthEndpoint,
        (),
        "world",
        headerAuth(Header.Authorization.Basic("alice", "secret")),
      )
      val response = InProcessDispatcher.dispatchWith(contextAuthRoute, request, Context(Greeter("hi")))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(contextAuthEndpoint.output, response) == Right("hi:world:alice"),
      )
    },
    test(".call works when a Client wrapper injects Basic credentials") {
      val base   = InProcessDispatcher.clientFor(basicUnauthorizedRoute)
      val client = injectingClient(base, headerAuth(Header.Authorization.Basic("alice", "secret")))
      val result = basicUnauthorizedEndpoint.call(client, "world")
      assertTrue(result == "world:alice")
    },
    test(".call works when a Client wrapper injects Bearer credentials") {
      val base   = InProcessDispatcher.clientFor(bearerRoute)
      val client = injectingClient(base, headerAuth(Header.Authorization.Bearer("token-123")))
      val result = bearerEndpoint.call(client, "world")
      assertTrue(result == "world:token-123")
    },
    test(".call without credentials fails clearly instead of attempting a body decode") {
      val base    = InProcessDispatcher.clientFor(basicUnauthorizedRoute)
      val missing =
        try {
          basicUnauthorizedEndpoint.call(base, "world")
          None
        } catch {
          case error: IllegalArgumentException => Some(error.getMessage)
        }
      assertTrue(
        missing.exists(message =>
          message.contains("does not encode endpoint.auth") &&
            message.contains("Client") &&
            message.contains("credentials"),
        ),
      )
    },
    test("an exact Input field-name match wins over an auth credential of the same type") {
      val response = InProcessDispatcher.dispatch(customShadowFieldRoute, customShadowRequest(header = true))
      val failed   = InProcessDispatcher.dispatch(customShadowFieldRoute, customShadowRequest(header = false))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(customShadowEndpoint.output, response) == Right("from-body"),
        failed.status == Status.Unauthorized,
      )
    },
    test("the auth credential remains available under an unambiguous parameter name") {
      val response = InProcessDispatcher.dispatch(customShadowBothRoute, customShadowRequest(header = true))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(customShadowEndpoint.output, response) == Right("from-body:from-header"),
      )
    },
  )
}
