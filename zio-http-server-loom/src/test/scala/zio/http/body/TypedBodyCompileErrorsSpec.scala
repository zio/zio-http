package zio.http.body

import scala.compiletime.testing.typeCheckErrors

import zio.test._

/**
 * The compiler is the reviewer for the typed body contract: these are the
 * mistakes an AI (or a human in a hurry) actually writes. Each rejected case
 * asserts the text users see, not just "some error".
 */
object TypedBodyCompileErrorsSpec extends ZIOSpecDefault {

  private inline def errors(inline code: String): List[String] =
    typeCheckErrors(code).map(_.message)

  private inline def hasError(inline code: String, expected: String): zio.test.TestResult =
    assertTrue(errors(code).exists(_.contains(expected)))

  def spec = suite("TypedBodyCompileErrorsSpec")(
    suite("rejected: respond before drain")(
      test("a HasBody request cannot be answered directly") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody], response: Response): Response | Halt =
  req.respond(response)
""",
          "Cannot respond to TypedRequest[zio.http.body.HasBody] before its body is drained or discarded",
        )
      },
      test("a HasBody request cannot be answered through an inferred-return helper") {
        hasError(
          """
import zio.http._
import zio.http.body._
def helper(req: TypedRequest[HasBody], response: Response) = req.respond(response)
""",
          "Cannot respond to TypedRequest[zio.http.body.HasBody] before its body is drained or discarded",
        )
      },
      test("peeking at the first chunk does not drain the body") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody], response: Response): Response | Halt =
  req.cursor.next() match {
    case Read.Data(_) => req.respond(response)
    case Read.End     => req.respond(response)
  }
""",
          "Cannot respond to TypedRequest[zio.http.body.HasBody]",
        )
      },
    ),
    suite("rejected: read the body twice")(
      test("the eager body accessor does not exist") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody]): Int =
  req.body.toChunk.length
""",
          "TypedRequest has no eager `body` accessor",
        )
      },
      test("a drained body has no second cursor") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody]) =
  req.drain().cursor
""",
          "value cursor is not a member of zio.http.body.Drained",
        )
      },
    ),
    suite("rejected: use after discard")(
      test("a discarded body has no cursor") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody], response: Response) =
  req.discard(response).cursor
""",
          "value cursor is not a member of zio.http.body.BodyResult",
        )
      },
    ),
    suite("rejected: state confusion and forged results")(
      test("BodyResult.NoBody cannot be forged") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(response: Response): BodyResult =
  BodyResult.NoBody(response)
""",
          "value NoBody is not a member of object zio.http.body.BodyResult",
        )
      },
      test("BodyResult.empty cannot be forged") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(response: Response): BodyResult =
  BodyResult.empty(response)
""",
          "value empty is not a member of object zio.http.body.BodyResult",
        )
      },
      test("a bodyless request has no cursor") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[Bodyless]) =
  req.cursor
""",
          "TypedRequest[zio.http.body.Bodyless] has no readable body",
        )
      },
      test("a bodyless request cannot be discarded") {
        hasError(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[Bodyless], response: Response): BodyResult =
  req.discard(response)
""",
          "TypedRequest[zio.http.body.Bodyless] has no readable body",
        )
      },
    ),
    suite("accepted: the legal flows")(
      test("readAll, then respond") {
        val messages = errors(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody]): BodyResult =
  req.cursor.readAll() match {
    case (drained, bytes) => drained.respond(Response.text(Status.Ok, bytes.length.toString))
  }
""",
        )
        assertTrue(messages.isEmpty)
      },
      test("text with a limit") {
        val messages = errors(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody]): BodyResult =
  req.cursor.text(1024) match {
    case (drained, value) => drained.respond(Response.text(Status.Ok, value))
  }
""",
        )
        assertTrue(messages.isEmpty)
      },
      test("discard, then answer") {
        val messages = errors(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[HasBody]): BodyResult =
  req.discard(Response.text(Status.PayloadTooLarge, "too large"))
""",
        )
        assertTrue(messages.isEmpty)
      },
      test("bodyless: respond directly") {
        val messages = errors(
          """
import zio.http._
import zio.http.body._
def handler(req: TypedRequest[Bodyless]): Response | Halt =
  req.respond(Response.text(Status.Ok, "pong"))
""",
        )
        assertTrue(messages.isEmpty)
      },
      test("handler(...) accepts both typed shapes, so routes never name an adapter") {
        val messages = errors(
          """
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.body._
val routes = Routes(
  Route(RoutePattern(Method.POST, "/echo"), handler((req: TypedRequest[HasBody]) =>
    req.cursor.readAll()._1.respond(Response.text(Status.Ok, "ok")))),
  Route(RoutePattern(Method.GET, "/ping"), handler((req: TypedRequest[Bodyless]) =>
    req.respond(Response.text(Status.Ok, "pong")))),
)
""",
        )
        assertTrue(messages.isEmpty)
      },
    ),
  )
}
