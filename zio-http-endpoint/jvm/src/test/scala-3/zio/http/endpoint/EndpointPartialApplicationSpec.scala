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

import zio.blocks.combinators.Tuples
import zio.blocks.context.Context
import zio.blocks.docs.Doc
import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, RoutePattern}
import zio.blocks.schema.Schema
import zio.http.{Header, Headers, Method, Path, Request, Status, URL, Version}

/**
 * Tests partial input application on Scala 3: a handler may declare the full
 * `Input` value or a subset of a case-class `Input`'s fields matched by
 * parameter name and type, alongside `Request`/`Scope`, auth credentials, and
 * `Context` requirements.
 */
object EndpointPartialApplicationSpec extends ZIOSpecDefault {

  final case class PartialInput(userId: Int, active: Boolean) derives Schema
  final case class UnitFieldInput(ignored: Unit) derives Schema
  final case class Greeter(prefix: String)

  final case class HeaderQueryInput(userId: Int, trace: String, active: Boolean) derives Schema

  private val appendActive =
    new Tuples.Tuples[(Int, String), Boolean] {
      type Out = HeaderQueryInput
      def combine(left: (Int, String), right: Boolean): Out         = HeaderQueryInput(left._1, left._2, right)
      def separate(out: HeaderQueryInput): ((Int, String), Boolean) =
        ((out.userId, out.trace), out.active)
    }

  private val queryHeaderInputCodec: HttpCodec[CodecKind.Request, HeaderQueryInput] =
    HttpCodec
      .query[Int]("userId", Schema[Int])
      .++[String, (Int, String)](HttpCodec.requestHeader[String]("X-Trace", Schema[String]))(
        new Tuples.Tuples[Int, String] {
          type Out = (Int, String)
          def combine(left: Int, right: String): Out      = (left, right)
          def separate(out: (Int, String)): (Int, String) = out
        },
      )
      .++[Boolean, HeaderQueryInput](HttpCodec.query[Boolean]("active", Schema[Boolean]))(appendActive)

  private val partialEndpoint: Endpoint[Unit, PartialInput, Int, String, AuthType.None.type] =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "partial"),
      HttpCodec.Body[CodecKind.Request, PartialInput](Schema[PartialInput]),
      HttpCodec.Body[CodecKind.Response, Int](Schema[Int]),
      HttpCodec.Body[CodecKind.Response, String](Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private val headerQueryEndpoint =
    Endpoint(
      RoutePattern(Method.GET, Path.root / "partial-hq"),
      queryHeaderInputCodec,
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private val authEndpoint =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "partial-auth"),
      HttpCodec.Body[CodecKind.Request, PartialInput](Schema[PartialInput]),
      HttpCodec.Body[CodecKind.Response, Int](Schema[Int]),
      HttpCodec.Body[CodecKind.Response, String](Schema[String]),
      AuthType.Basic,
      Doc.empty,
    )

  private val unitEndpoint: Endpoint[Unit, Unit, Int, String, AuthType.None.type] =
    Endpoint(
      RoutePattern(Method.GET, Path.root / "partial-unit"),
      HttpCodec.empty[CodecKind.Request],
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private val unitFieldEndpoint: Endpoint[Unit, UnitFieldInput, Int, String, AuthType.None.type] =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "partial-unit-field"),
      HttpCodec.Body[CodecKind.Request, UnitFieldInput](Schema[UnitFieldInput]),
      HttpCodec.Body[CodecKind.Response, Int](Schema[Int]),
      HttpCodec.Body[CodecKind.Response, String](Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private val fullRoute = partialEndpoint.implement[EndpointResultHandler.Id] { (input: PartialInput) =>
    s"${input.userId}:${input.active}"
  }

  private val singleFieldRoute = partialEndpoint.implement[EndpointResultHandler.Id] { (userId: Int) =>
    s"user=$userId"
  }

  private val multiFieldRoute = partialEndpoint.implement[EndpointResultHandler.Id] { (active: Boolean, userId: Int) =>
    s"active=$active user=$userId"
  }

  private val headerQueryRoute: zio.http.Route[Greeter] =
    headerQueryEndpoint.implement[EndpointResultHandler.Id] {
      (userId: Int, active: Boolean, request: Request, greeter: Greeter) =>
        s"${request.method} ${greeter.prefix} $userId $active"
    }

  private val authRoute = authEndpoint.implement[EndpointResultHandler.Id] {
    (userId: Int, basic: Header.Authorization.Basic) => s"${basic.username}:$userId"
  }

  private val zeroArgRoute = unitEndpoint.implement[EndpointResultHandler.Id] { () =>
    "zero"
  }

  private val zeroArgUnitFieldRoute = unitFieldEndpoint.implement[EndpointResultHandler.Id] { () =>
    "zero-field"
  }

  private def request(input: PartialInput): Request =
    Request(
      method = Method.POST,
      url = URL.fromPath(Path.root / "partial"),
      headers = Headers.empty,
      body = EndpointCodec.encodeRequestBody(partialEndpoint.input, input),
      version = Version.`HTTP/1.1`,
    )

  def spec = suite("EndpointPartialApplication")(
    test("handler can accept the full Input value") {
      val response = InProcessDispatcher.dispatch(fullRoute, request(PartialInput(7, active = true)))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(partialEndpoint.output, response) == Right("7:true"),
      )
    },
    test("handler can consume a single field subset by name and type") {
      val response = InProcessDispatcher.dispatch(singleFieldRoute, request(PartialInput(9, active = false)))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(partialEndpoint.output, response) == Right("user=9"),
      )
    },
    test("handler can consume a multi-field subset in any order") {
      val response = InProcessDispatcher.dispatch(multiFieldRoute, request(PartialInput(3, active = true)))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(partialEndpoint.output, response) == Right("active=true user=3"),
      )
    },
    test("subset fields combine with Request, Context, query, and header parameters") {
      val req      = EndpointBridge.buildRequestPublic(
        headerQueryEndpoint,
        (),
        HeaderQueryInput(userId = 7, trace = "trace-7", active = true),
      )
      val response = InProcessDispatcher.dispatchWith(headerQueryRoute, req, Context(Greeter("hi")))
      assertTrue(
        req.url.queryParams.getFirst("userId").toOption == Some("7"),
        req.url.queryParams.getFirst("active").toOption == Some("true"),
        req.headers.rawGet("X-Trace").toOption == Some("trace-7"),
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(headerQueryEndpoint.output, response) == Right("GET hi 7 true"),
      )
    },
    test("partial input combines with an auth credential parameter") {
      val req      = Request(
        method = Method.POST,
        url = URL.fromPath(Path.root / "partial-auth"),
        headers = Headers.empty.add(Header.Authorization.Basic("alice", "secret")),
        body = EndpointCodec.encodeRequestBody(authEndpoint.input, PartialInput(7, active = true)),
        version = Version.`HTTP/1.1`,
      )
      val response = InProcessDispatcher.dispatch(authRoute, req)
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(authEndpoint.output, response) == Right("alice:7"),
      )
    },
    test("zero-argument handler is accepted when Input is Unit") {
      val req      = Request(
        method = Method.GET,
        url = URL.fromPath(Path.root / "partial-unit"),
        headers = Headers.empty,
        body = zio.http.Body.empty,
        version = Version.`HTTP/1.1`,
      )
      val response = InProcessDispatcher.dispatch(zeroArgRoute, req)
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(unitEndpoint.output, response) == Right("zero"),
      )
    },
    test("zero-argument handler is accepted when Input is a case class with a single Unit field") {
      val req      = Request(
        method = Method.POST,
        url = URL.fromPath(Path.root / "partial-unit-field"),
        headers = Headers.empty,
        body = EndpointCodec.encodeRequestBody(unitFieldEndpoint.input, UnitFieldInput(())),
        version = Version.`HTTP/1.1`,
      )
      val response = InProcessDispatcher.dispatch(zeroArgUnitFieldRoute, req)
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(unitFieldEndpoint.output, response) == Right("zero-field"),
      )
    },
    test("a field-name-matched parameter with a mismatched type is a compile error") {
      assertZIO(typeCheck {
        """
        partialEndpoint.implement[EndpointResultHandler.Id] { (userId: String) => userId }
        """
      })(Assertion.isLeft(Assertion.containsString("does not match Input field")))
    },
    test("an unknown field-style parameter is a compile error") {
      assertZIO(typeCheck {
        """
        partialEndpoint.implement[EndpointResultHandler.Id] { (missing: Int) => missing.toString }
        """
      })(Assertion.isLeft(Assertion.containsString("does not match any Input field by name")))
    },
    test("a field marked .unused can be consumed by its unwrapped type or Unused type at compile time") {
      assertZIO(typeCheck {
        """
        import zio.http.endpoint.Unused
        final case class MarkedInput(userId: Int, debug: Unused[Boolean]) derives zio.blocks.schema.Schema
        val ep: Endpoint[Unit, MarkedInput, Int, String, AuthType.None.type] = Endpoint(
          RoutePattern(Method.POST, Path.root / "marked-typecheck"),
          HttpCodec.Body[CodecKind.Request, MarkedInput](Schema[MarkedInput]),
          HttpCodec.Body[CodecKind.Response, Int](Schema[Int]),
          HttpCodec.Body[CodecKind.Response, String](Schema[String]),
          AuthType.None,
          Doc.empty,
        )
        val unwrapped: zio.http.Route[Nothing] =
          ep.implement[EndpointResultHandler.Id] { (userId: Int, debug: Boolean) => s"$userId:$debug" }
        val wrapped: zio.http.Route[Nothing] =
          ep.implement[EndpointResultHandler.Id] { (userId: Int, debug: Unused[Boolean]) =>
            s"$userId:${debug.value}"
          }
        """
      })(Assertion.isRight(Assertion.anything))
    },
  )
}
