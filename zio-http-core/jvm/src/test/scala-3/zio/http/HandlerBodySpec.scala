package zio.http

import zio.blocks.context.Context
import zio.blocks.endpoint.PathCodec._
import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
import zio.blocks.maybe.Maybe
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.Schema
import zio.blocks.scope.Scope
import zio.http.RouteBinding._
import zio.http.schema.{BodyCodec, BodyDecodeError}
import zio.test._

import scala.compiletime.testing.typeChecks

object HandlerBodySpec extends ZIOSpecDefault {

  final case class Person(name: String, age: Int)
  object Person {
    given Schema[Person] = Schema.derived
  }

  final case class AuthCtx(userId: String)

  final case class ProfileContext(name: String)
  object ProfileContext {
    given Schema[ProfileContext] = Schema.derived
  }

  final case class PlainPayload(value: String)
  object PlainPayload {
    given Schema[PlainPayload] = Schema.derived
  }

  private val jsonMediaType: MediaType  = MediaType.parse("application/json").toOption.get
  private val plainMediaType: MediaType = MediaType.parse("text/plain").toOption.get

  private def urlPath(segments: String*): Path =
    segments.foldLeft(Path.root)(_ / _)

  private def jsonBody(raw: String): Body =
    Body.fromArray(raw.getBytes("UTF-8"), ContentType.`application/json`)

  private def post[Ctx](
    route: Route[Ctx],
    context: Context[Ctx],
    path: Path,
    body: Body,
  ): Response | Halt = {
    val extracted = route.pattern.decode(Method.POST, path).getOrElse(throw new RuntimeException("path did not match"))
    val request   = Request.post(URL.root.copy(path = path), body)
    route.handler.handle(request, context, extracted, Scope.global)
  }

  def spec = suite("HandlerBody")(
    test("POST route decodes JSON body from a Schema-only implicit BodyCodec") {
      val route  = Method.POST / "users" ->
        handler((user: Person) => Response.text(s"${user.name}:${user.age}"))
      val result = post(route, Context.empty, urlPath("users"), jsonBody("""{"name":"Ada","age":36}"""))
      assertTrue(result == Response.text("Ada:36"))
    },
    test("malformed JSON returns 400 Halt with the decode message and does not invoke the handler") {
      var called          = false
      val route           = Method.POST / "users" ->
        handler { (user: Person) =>
          called = true
          Response.text(s"${user.name}:${user.age}")
        }
      val raw             = """{"name":"""
      val body            = jsonBody(raw)
      val result          = post(route, Context.empty, urlPath("users"), body)
      val expectedMessage =
        BodyCodec.json[Person].decode(body, Maybe.present(ContentType.`application/json`)) match {
          case BodyDecodeError.Malformed(message, _) => message
          case other => throw new IllegalStateException(s"expected Malformed, got $other")
        }
      result match {
        case Halt(response) =>
          assertTrue(
            response.status == Status.BadRequest,
            response.body.asString() == expectedMessage,
            !called,
          )
        case other          => assertTrue(false)
      }
    },
    test("mismatched Content-Type returns 415 Halt and does not invoke the handler") {
      var called = false
      val route  = Method.POST / "users" ->
        handler { (user: Person) =>
          called = true
          Response.text(s"${user.name}:${user.age}")
        }
      val body   = Body.fromArray("""{"name":"Ada","age":36}""".getBytes("UTF-8"), ContentType.`text/plain`)
      val result = post(route, Context.empty, urlPath("users"), body)
      result match {
        case Halt(response) =>
          assertTrue(
            response.status == Status.UnsupportedMediaType,
            !called,
          )
        case other          => assertTrue(false)
      }
    },
    test("accepts a request with no explicit Content-Type header when the body carries JSON") {
      val route     = Method.POST / "users" ->
        handler((user: Person) => Response.text(s"${user.name}:${user.age}"))
      val body      = jsonBody("""{"name":"Ada","age":36}""")
      val path      = urlPath("users")
      val extracted =
        route.pattern.decode(Method.POST, path).getOrElse(throw new RuntimeException("path did not match"))
      val request   = Request.post(URL.root.copy(path = path), body)
      val result    = route.handler.handle(request, Context.empty, extracted, Scope.global)
      assertTrue(
        !request.headers.contains("content-type"),
        result == Response.text("Ada:36"),
      )
    },
    test("accepts an application/*+json content type") {
      val route       = Method.POST / "users" ->
        handler((user: Person) => Response.text(s"${user.name}:${user.age}"))
      val problemJson = ContentType(MediaType.parse("application/problem+json").toOption.get)
      val body        = Body.fromArray("""{"name":"Ada","age":36}""".getBytes("UTF-8"), problemJson)
      val result      = post(route, Context.empty, urlPath("users"), body)
      assertTrue(result == Response.text("Ada:36"))
    },
    test("an explicit custom BodyCodec overrides the schema-derived JSON codec") {
      given customBodyCodec: BodyCodec[PlainPayload] =
        BodyCodec.make[PlainPayload](plainMediaType)(
          body => PlainPayload(body.asString()),
          value => Body.fromString(value.value),
        )
      val route                                      = Method.POST / "plain" ->
        handler((payload: PlainPayload) => Response.text(s"custom:${payload.value}"))

      val textResult = post(route, Context.empty, urlPath("plain"), Body.fromString("hello"))
      val jsonResult = post(route, Context.empty, urlPath("plain"), jsonBody("""{"value":"hello"}"""))

      assertTrue(
        textResult == Response.text("custom:hello"),
        jsonResult match {
          case Halt(response) => response.status == Status.UnsupportedMediaType
          case _              => false
        },
      )
    },
    test("path variable name wins over body for a Schema-bearing type and mixes with a JSON body") {
      val route  = Method.POST / int("id") ->
        handler((id: Int, user: Person) => Response.text(s"$id:${user.name}:${user.age}"))
      val result = post(route, Context.empty, urlPath("42"), jsonBody("""{"name":"Ada","age":36}"""))
      assertTrue(result == Response.text("42:Ada:36"))
    },
    test("body parameter can precede the path variable and other parameters") {
      val route  = Method.POST / int("id") ->
        handler((user: Person, id: Int) => Response.text(s"${user.name}:$id"))
      val result = post(route, Context.empty, urlPath("7"), jsonBody("""{"name":"Grace","age":40}"""))
      assertTrue(result == Response.text("Grace:7"))
    },
    test("path variable with a Schema-bearing type is not decoded as a body when no body is present") {
      val route  = Method.POST / int("id") ->
        handler((id: Int) => Response.text(s"id=$id"))
      val result = post(route, Context.empty, urlPath("9"), Body.empty)
      assertTrue(result == Response.text("id=9"))
    },
    test("Request parameter combines with a JSON body") {
      val route  = Method.POST / "users" ->
        handler((request: Request, user: Person) => Response.text(s"${request.method}:${user.name}:${user.age}"))
      val result = post(route, Context.empty, urlPath("users"), jsonBody("""{"name":"Ada","age":36}"""))
      assertTrue(result == Response.text("POST:Ada:36"))
    },
    test("schema-less context requirement combines with a JSON body") {
      val route: Route[AuthCtx] = Method.POST / "secure" ->
        handler((auth: AuthCtx, user: Person) => Response.text(s"${auth.userId}:${user.name}"))
      val result = post(route, Context(AuthCtx("alice")), urlPath("secure"), jsonBody("""{"name":"Ada","age":36}"""))
      assertTrue(result == Response.text("alice:Ada"))
    },
    test("mixed Request, context, body, and path parameters in any order") {
      val route: Route[AuthCtx] = Method.POST / int("id") ->
        handler((request: Request, auth: AuthCtx, user: Person, id: Int) =>
          Response.text(s"${request.method}:${auth.userId}:${user.name}:$id"),
        )
      val result                = post(
        route,
        Context(AuthCtx("alice")),
        urlPath("5"),
        jsonBody("""{"name":"Ada","age":36}"""),
      )
      assertTrue(result == Response.text("POST:alice:Ada:5"))
    },
    test("body plus context produces the compile-time Handler.Ctx type") {
      assertTrue(
        typeChecks("""
          import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
          import zio.http.RouteBinding._
          import zio.http.{Method, Response, Route}

          final case class SnippetCtx(userId: String)
          final case class SnippetPerson(name: String)
          implicit val snippetSchema: zio.blocks.schema.Schema[SnippetPerson] =
            zio.blocks.schema.Schema.derived

          val route: Route[SnippetCtx] =
            Method.POST / "x" -> handler((ctx: SnippetCtx, p: SnippetPerson) => Response.text(ctx.userId + p.name))
        """),
        !typeChecks("""
          import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
          import zio.http.RouteBinding._
          import zio.http.{Method, Response, Route}

          final case class SnippetCtx(userId: String)
          final case class SnippetPerson(name: String)
          implicit val snippetSchema: zio.blocks.schema.Schema[SnippetPerson] =
            zio.blocks.schema.Schema.derived

          val route: Route[Any] =
            Method.POST / "x" -> handler((ctx: SnippetCtx, p: SnippetPerson) => Response.text(ctx.userId + p.name))
        """),
      )
    },
    test("more than one body-capable unmatched parameter is a compile error") {
      assertZIO(typeCheck {
        """
          import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
          import zio.http.RouteBinding._
          import zio.http.{Method, Response, Route}
          import zio.blocks.schema.Schema

          final case class SnippetBodyA(x: Int)
          final case class SnippetBodyB(y: String)
          implicit val snippetSchemaA: Schema[SnippetBodyA] = Schema.derived
          implicit val snippetSchemaB: Schema[SnippetBodyB] = Schema.derived

          val route: Route[Any] =
            Method.POST / "x" -> handler((a: SnippetBodyA, b: SnippetBodyB) => Response.ok)
        """
      })(Assertion.isLeft(Assertion.containsString("multiple request body parameters")))
    },
    test("a schema-bearing context-shaped type is classified as the request body") {
      val route: Route[Any] = Method.POST / "profile" ->
        handler((profile: ProfileContext) => Response.text(s"profile:${profile.name}"))
      val result            = post(route, Context.empty, urlPath("profile"), jsonBody("""{"name":"Ada"}"""))
      assertTrue(result == Response.text("profile:Ada"))
    },
  )
}
