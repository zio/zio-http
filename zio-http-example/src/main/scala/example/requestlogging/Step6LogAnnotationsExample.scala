//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file OrderRoutes.scala
// Run from this folder:  scala-cli run Step6LogAnnotationsExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.requestlogging.Step6LogAnnotationsExample"

package example.requestlogging

import java.util.UUID

import zio._

import zio.http._

/**
 * Log HTTP Requests — Adding a Request ID with `Middleware.logAnnotate`
 *
 * Annotates every log line written while a request is handled, the request log
 * line included, with the service name and a request ID. The request ID comes
 * from the `X-Request-Id` header, or is a new UUID when the request has none.
 */
object Step6LogAnnotationsExample extends ZIOAppDefault {
  val requestId: Middleware[Any] =
    Middleware.logAnnotate { (request: Request) =>
      val id = request.headers.get("X-Request-Id").getOrElse(UUID.randomUUID().toString)
      Set(LogAnnotation("request_id", id))
    }

  val app: Routes[Any, Response] =
    OrderRoutes.routes @@
      Middleware.requestLogging() @@
      requestId @@
      Middleware.logAnnotate("service", "orders")

  val run = Server.serve(app).provide(Server.default)
}
