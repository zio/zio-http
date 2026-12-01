//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file OrderRoutes.scala
// Run from this folder:  scala-cli run Step7TracingExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.requestlogging.Step7TracingExample"

package example.requestlogging

import zio._

import zio.http._

/**
 * Log HTTP Requests — Where Tracing Fits
 *
 * Runs every request inside a log span named after its method and route
 * pattern, such as `GET /orders/{orderId}`, and annotates its log lines with
 * `http.method`, `http.route`, and `http.target`.
 */
object Step7TracingExample extends ZIOAppDefault {
  val app: Routes[Any, Response] =
    OrderRoutes.routes @@
      Middleware.requestLogging() @@
      Middleware.tracing()

  val run = Server.serve(app).provide(Server.default)
}
