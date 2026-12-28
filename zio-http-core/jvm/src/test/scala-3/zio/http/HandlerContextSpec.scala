package zio.http

import zio.blocks.context.Context
import zio.blocks.endpoint.PathCodec._
import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
import zio.blocks.scope.Scope
import zio.http.ResultType._
import zio.http.RouteBinding._
import zio.test._

import scala.compiletime.testing.typeChecks

object HandlerContextSpec extends ZIOSpecDefault {

  final case class AuthCtx(userId: String)
  final case class ReqId(value: String)

  private def urlPath(segments: String*): Path =
    segments.foldLeft(Path.root)(_ / _)

  private def run[Ctx](route: Route[Ctx], context: Context[Ctx], path: Path): Response | Halt = {
    val extracted = route.pattern.decode(Method.GET, path).getOrElse(throw new RuntimeException("path did not match"))
    route.handler.handle(Request.get(URL.root.copy(path = path)), context, extracted, Scope.global)
  }

  def spec = suite("HandlerContext (route handler ->)")(
    test("2-arg handler with Request and a context capability") {
      val route  = Method.GET / "me" ->
        handler { (r: Request, auth: AuthCtx) =>
          Response.text(s"${r.method}:${auth.userId}")
        }
      val result = run(route, Context(AuthCtx("alice")), urlPath("me"))
      assertTrue(result == responseAsResult(Response.text("GET:alice")))
    },
    test("3-arg handler resolves multiple context capabilities") {
      val route  = Method.GET / "me" ->
        handler { (r: Request, auth: AuthCtx, id: ReqId) =>
          Response.text(s"${auth.userId}/${id.value}")
        }
      val result = run(route, Context(AuthCtx("bob"), ReqId("req-42")), urlPath("me"))
      assertTrue(result == responseAsResult(Response.text("bob/req-42")))
    },
    test("route handler requiring context is not assignable to Route[Any] (compile-time context requirement)") {
      val snippet = """
        import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
        import zio.http.RouteBinding._
        import zio.http.{Method, Response, Route}

        final case class SnippetAuth(userId: String)
        val route: Route[SnippetAuth] =
          Method.GET / "me" -> handler((auth: SnippetAuth) => Response.text(auth.userId))
      """
      assertTrue(
        typeChecks(snippet),
        !typeChecks("""
          import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
          import zio.http.RouteBinding._
          import zio.http.{Method, Response, Route}

          final case class SnippetAuth(userId: String)
          val route: Route[Any] =
            Method.GET / "me" -> handler((auth: SnippetAuth) => Response.text(auth.userId))
        """),
      )
    },
    test("24-arg context handler (>22) executes correctly") {
      val route  = Method.GET / "ctx" ->
        handler {
          (
            r: Request,
            c1: C1,
            c2: C2,
            c3: C3,
            c4: C4,
            c5: C5,
            c6: C6,
            c7: C7,
            c8: C8,
            c9: C9,
            c10: C10,
            c11: C11,
            c12: C12,
            c13: C13,
            c14: C14,
            c15: C15,
            c16: C16,
            c17: C17,
            c18: C18,
            c19: C19,
            c20: C20,
            c21: C21,
            c22: C22,
            c23: C23,
          ) =>
            Response.text(s"${r.method}:${c1.v}/${c23.v}")
        }
      val ctx    = Context.empty
        .add(C1("1"))
        .add(C2("2"))
        .add(C3("3"))
        .add(C4("4"))
        .add(C5("5"))
        .add(C6("6"))
        .add(C7("7"))
        .add(C8("8"))
        .add(C9("9"))
        .add(C10("10"))
        .add(C11("11"))
        .add(C12("12"))
        .add(C13("13"))
        .add(C14("14"))
        .add(C15("15"))
        .add(C16("16"))
        .add(C17("17"))
        .add(C18("18"))
        .add(C19("19"))
        .add(C20("20"))
        .add(C21("21"))
        .add(C22("22"))
        .add(C23("23"))
      val result = run(route, ctx, urlPath("ctx"))
      assertTrue(result == responseAsResult(Response.text("GET:1/23")))
    },
  )

  final case class C1(v: String); final case class C2(v: String); final case class C3(v: String)
  final case class C4(v: String); final case class C5(v: String); final case class C6(v: String)
  final case class C7(v: String); final case class C8(v: String); final case class C9(v: String)
  final case class C10(v: String); final case class C11(v: String); final case class C12(v: String)
  final case class C13(v: String); final case class C14(v: String); final case class C15(v: String)
  final case class C16(v: String); final case class C17(v: String); final case class C18(v: String)
  final case class C19(v: String); final case class C20(v: String); final case class C21(v: String)
  final case class C22(v: String); final case class C23(v: String)
}
