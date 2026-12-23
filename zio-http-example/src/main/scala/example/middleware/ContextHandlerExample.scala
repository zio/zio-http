package example.middleware

import zio._
import zio.blocks.context.IsNominalType
import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
import zio.http._
import zio.http.RouteBinding._

object ContextHandlerExample extends ZIOAppDefault {

  final case class User(id: String, role: String)
  implicit val userIsNominal: IsNominalType[User] = IsNominalType.derived[User]

  val routes: Routes[User] = Routes(
    Method.GET / "me" -> handler { (req: Request, user: User) =>
      Response.text(s"User ${user.id} with role ${user.role}")
    }
  )

  // Provide the context via a middleware (using the now type-preserving custom)
  val provideUser: Middleware[Any, User] = Middleware.custom { (_: Request, _: Scope) =>
    (Response.ok, User("42", "admin"))
  }

  val app: Routes[Any] = routes @@ provideUser

  val run = Server.serve(app).provide(Server.default)
}
