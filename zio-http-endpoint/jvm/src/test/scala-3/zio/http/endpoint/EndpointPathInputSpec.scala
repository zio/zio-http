/*
 * Copyright 2026 the ZIO HTTP Contributors.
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

import zio.blocks.context.Context
import zio.blocks.docs.Doc
import zio.blocks.endpoint.PathCodec._
import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, PathCodec, RoutePattern}
import zio.blocks.schema.Schema
import zio.http.{Header, Headers, LiveTestServer, Method, Path, Request, Response, Status, URL, Version}
import zio.http.testkit.InProcessDispatcher

/**
 * Route path variables (`PathInput`) are threaded from the route's
 * `RoutePattern` into `.implement` handlers and into `.call` requests.
 *
 * A handler may accept the whole `PathInput` value or, when `PathInput` is a
 * case class, project its fields by name and type. Tests cover int, String and
 * transformed `PathCodec` captures, partial field projection, combination with
 * Input/auth/Context parameters, and `.call` round trips through the in-process
 * client.
 */
object EndpointPathInputSpec extends ZIOSpecDefault {

  final case class PetId(value: Int)
  final case class Greeter(prefix: String)
  final case class Note(body: String) derives Schema

  private def emptyInput: HttpCodec[CodecKind.Request, Unit] =
    HttpCodec.empty[CodecKind.Request]

  private val intEndpoint: Endpoint[Int, Unit, String, Int, AuthType.None.type] =
    Endpoint(
      Method.GET / "pets" / PathCodec.int("petId"),
      emptyInput,
      HttpCodec.responseBody(Schema[String]),
      HttpCodec.responseBody(Schema[Int]),
      AuthType.None,
      Doc.empty,
    )

  private val stringEndpoint: Endpoint[String, Unit, Int, String, AuthType.None.type] =
    Endpoint(
      Method.GET / "owners" / PathCodec.string("owner"),
      emptyInput,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private val transformedEndpoint: Endpoint[PetId, Unit, String, Int, AuthType.None.type] =
    Endpoint(
      Method.GET / "transformed" / PathCodec.int("petId").transform(PetId(_))(_.value),
      emptyInput,
      HttpCodec.responseBody(Schema[String]),
      HttpCodec.responseBody(Schema[Int]),
      AuthType.None,
      Doc.empty,
    )

  private val combinedEndpoint: Endpoint[Int, String, Int, String, AuthType.Basic] =
    Endpoint(
      Method.POST / "pets" / PathCodec.int("petId"),
      HttpCodec.requestBody(Schema[String]),
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.Basic,
      Doc.empty,
    )

  private val partialInputEndpoint: Endpoint[Int, Note, Int, String, AuthType.None.type] =
    Endpoint(
      Method.POST / "partial-pets" / PathCodec.int("petId"),
      HttpCodec.requestBody(Schema[Note]),
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private val intRoute = intEndpoint.implement[EndpointResultHandler.Id] { (petId: Int) =>
    petId * 2
  }

  private val stringRoute = stringEndpoint.implement[EndpointResultHandler.Id] { (owner: String) =>
    owner.toUpperCase
  }

  private val transformedWholeRoute = transformedEndpoint.implement[EndpointResultHandler.Id] { (petId: PetId) =>
    petId.value * 3
  }

  private val transformedFieldRoute = transformedEndpoint.implement[EndpointResultHandler.Id] { (value: Int) =>
    value * 4
  }

  private val combinedRoute: zio.http.Route[Greeter] =
    combinedEndpoint.implement[EndpointResultHandler.Id] {
      (petId: Int, body: String, basic: Header.Authorization.Basic, greeter: Greeter) =>
        s"${greeter.prefix}:${basic.username}:$petId:$body"
    }

  private val partialInputRoute = partialInputEndpoint.implement[EndpointResultHandler.Id] {
    (petId: Int, body: String) => s"$petId:$body"
  }

  private def requestFor[P, I, E, O, A <: AuthType](
    endpoint: Endpoint[P, I, E, O, A],
    pathInput: P,
    input: I,
  ): Request =
    EndpointBridge.buildRequestPublic(endpoint, pathInput, input)

  def spec = suite("EndpointPathInput")(
    test("int path capture is injected into the handler and round-trips through .call") {
      val request  = requestFor(intEndpoint, 42, ())
      val response = InProcessDispatcher.dispatch(intRoute, request)
      val client   = InProcessDispatcher.clientFor(intRoute)
      val called   = intEndpoint.call(client, 42, ())
      assertTrue(
        request.url.path == Path.root / "pets" / "42",
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(intEndpoint.output, response) == Right(84),
        called == 84,
      )
    },
    test("String path capture is injected into the handler and round-trips through .call") {
      val request  = requestFor(stringEndpoint, "alice", ())
      val response = InProcessDispatcher.dispatch(stringRoute, request)
      val client   = InProcessDispatcher.clientFor(stringRoute)
      val called   = stringEndpoint.call(client, "alice", ())
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(stringEndpoint.output, response) == Right("ALICE"),
        called == "ALICE",
      )
    },
    test("transformed PathCodec injects the domain type as whole PathInput") {
      val request  = requestFor(transformedEndpoint, PetId(7), ())
      val response = InProcessDispatcher.dispatch(transformedWholeRoute, request)
      val client   = InProcessDispatcher.clientFor(transformedWholeRoute)
      val called   = transformedEndpoint.call(client, PetId(7), ())
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(transformedEndpoint.output, response) == Right(21),
        called == 21,
      )
    },
    test("a case-class PathInput field can be projected by name and type") {
      val request  = requestFor(transformedEndpoint, PetId(5), ())
      val response = InProcessDispatcher.dispatch(transformedFieldRoute, request)
      val client   = InProcessDispatcher.clientFor(transformedFieldRoute)
      val called   = transformedEndpoint.call(client, PetId(5), ())
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(transformedEndpoint.output, response) == Right(20),
        called == 20,
      )
    },
    test("path capture combines with Input, auth credential and Context parameters") {
      val request  = requestFor(combinedEndpoint, 9, "hello")
        .addHeaders(Headers.empty.add(Header.Authorization.Basic("alice", "secret")))
      val response = InProcessDispatcher.dispatchWith(combinedRoute, request, Context(Greeter("ctx")))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(combinedEndpoint.output, response) == Right("ctx:alice:9:hello"),
      )
    },
    test("path capture combines with a partial Input field handler") {
      val request  = requestFor(partialInputEndpoint, 11, Note("hello"))
      val response = InProcessDispatcher.dispatch(partialInputRoute, request)
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(partialInputEndpoint.output, response) == Right("11:hello"),
      )
    },
    test("int path capture round-trips through a real loopback HTTP client") {
      zio.ZIO.attemptBlocking {
        LiveTestServer.withServer(zio.http.Routes(intRoute), Context.empty) { server =>
          val absoluteClient = new zio.http.Client {
            def send(request: Request): Response = {
              val url = server.baseUrl
                .path(request.url.path)
                .addQueryParams(request.url.queryParams)
              server.client.send(request.url(url))
            }
          }
          val called         = intEndpoint.call(absoluteClient, 42, ())
          assertTrue(
            server.port > 0,
            called == 84,
          )
        }
      }
    },
  )
}
