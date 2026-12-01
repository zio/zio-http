//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
//> using file MovieEndpoints.scala
// Run from this folder:  scala-cli run Concept3InputsAndErrorsExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.endpoint.fromroutes.Concept3InputsAndErrorsExample"

package example.endpoint.fromroutes

import zio._

import zio.http._

/**
 * From Routes to Declarative Endpoints — 3. Add Query Parameters, Bodies and
 * Typed Errors
 *
 * The whole movie API as endpoints, implemented and served.
 */
object Concept3InputsAndErrorsExample extends ZIOAppDefault {

  val movieRoutes: Routes[MovieRepo, Nothing] =
    Routes(
      MovieEndpoints.listMovies.implement(year => ZIO.serviceWithZIO[MovieRepo](_.list(year))),
      MovieEndpoints.getMovie.implement(id => ZIO.serviceWithZIO[MovieRepo](_.get(id))),
      MovieEndpoints.createMovie.implement(newMovie => ZIO.serviceWithZIO[MovieRepo](_.add(newMovie))),
    )

  def run = Server.serve(movieRoutes).provide(Server.default, MovieRepo.layer)
}
