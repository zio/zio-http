//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
// Run from this folder:  scala-cli run DeployableServer.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.deploy.DeployableServer"

package example.deploy

import zio._

import zio.http._

/**
 * Package and Deploy a ZIO HTTP Server — the complete server
 *
 * The server reads its settings from the environment with
 * `Server.configured()`, for example `ZIO_HTTP_SERVER_BINDING_PORT=9000` or
 * `ZIO_HTTP_SERVER_GRACEFUL_SHUTDOWN_TIMEOUT=30s`, and logs the mode chosen by
 * `ZIO_HTTP_MODE`. On SIGTERM it stops accepting connections and lets the
 * in-flight requests finish, so a `GET /report` sent just before
 * `docker stop` still gets its response.
 */
object DeployableServer extends ZIOAppDefault {

  val routes: Routes[Any, Response] =
    Routes(
      Method.GET / "health" -> handler(Response.text("OK")),
      Method.GET / "report" -> handler(ZIO.sleep(5.seconds).as(Response.text("Report ready"))),
    )

  val run =
    ZIO.logInfo(s"Starting in ${Mode.current} mode") *>
      Server.serve(routes).provide(Server.configured())
}
