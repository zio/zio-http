//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
// Run from this folder:  scala-cli run Concept2FirstEndpointExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.endpoint.fromroutes.Concept2FirstEndpointExample"

package example.endpoint.fromroutes

import zio._

import zio.http._
import zio.http.endpoint._

/**
 * From Routes to Declarative Endpoints — 2. Describe a Route as an Endpoint
 *
 * The `GET /movies` route rewritten as an endpoint: first the description, then
 * its implementation.
 */
object Concept2FirstEndpointExample extends ZIOAppDefault {

  val listMovies =
    Endpoint(Method.GET / "movies").out[List[Movie]]

  val listMoviesRoute =
    listMovies.implement(_ => ZIO.serviceWithZIO[MovieRepo](_.list(None)))

  def run = Server.serve(Routes(listMoviesRoute)).provide(Server.default, MovieRepo.layer)
}
