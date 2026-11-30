//> using scala 2.13.18
//> using dep dev.zio::zio-http:3.12.0
// Run from this folder:  scala-cli run BooksApp.scala
// Or from zio-http-example-rest-api-tutorial:  sbt "runMain example.restapi.part1.BooksApp"

package example.restapi.part1

import zio._
import zio.http._

/**
 * Build Your First REST API — Part 1: Your First Route
 *
 * A server with a single `GET /health` route that answers with the text `OK`.
 */
object BooksApp extends ZIOAppDefault {

  val routes: Routes[Any, Response] =
    Routes(
      Method.GET / "health" -> handler(Response.text("OK")),
    )

  def run = Server.serve(routes).provide(Server.default)
}
