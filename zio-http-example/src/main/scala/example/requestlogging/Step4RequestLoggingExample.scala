//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file OrderRoutes.scala
// Run from this folder:  scala-cli run Step4RequestLoggingExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.requestlogging.Step4RequestLoggingExample"

package example.requestlogging

import zio._

import zio.http._

/**
 * Log HTTP Requests — Logging Every Request with `Middleware.requestLogging`
 *
 * Serves the orders API on port 8080 and logs one line for every request it
 * serves, with the method, URL, status code, and duration.
 */
object Step4RequestLoggingExample extends ZIOAppDefault {
  val app: Routes[Any, Response] =
    OrderRoutes.routes @@ Middleware.requestLogging()

  val run = Server.serve(app).provide(Server.default)
}
