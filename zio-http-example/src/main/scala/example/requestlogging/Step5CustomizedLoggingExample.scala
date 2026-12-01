//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file OrderRoutes.scala
// Run from this folder:  scala-cli run Step5CustomizedLoggingExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.requestlogging.Step5CustomizedLoggingExample"

package example.requestlogging

import zio._

import zio.http._

/**
 * Log HTTP Requests — Choosing the Log Level and the Logged Headers
 *
 * Logs client and server errors at the WARN level and successful requests at
 * INFO, and adds the `User-Agent` request header and the `Content-Type`
 * response header to every request log line.
 */
object Step5CustomizedLoggingExample extends ZIOAppDefault {
  val requestLogging =
    Middleware.requestLogging(
      level = status => if (status.isError) LogLevel.Warning else LogLevel.Info,
      loggedRequestHeaders = Set(Header.UserAgent),
      loggedResponseHeaders = Set(Header.ContentType),
    )

  val app: Routes[Any, Response] =
    OrderRoutes.routes @@ requestLogging

  val run = Server.serve(app).provide(Server.default)
}
