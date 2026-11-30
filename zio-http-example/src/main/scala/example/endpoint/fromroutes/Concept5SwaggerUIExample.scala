//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
//> using file MovieEndpoints.scala
// Run from this folder:  scala-cli run Concept5SwaggerUIExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.endpoint.fromroutes.Concept5SwaggerUIExample"

package example.endpoint.fromroutes

import zio._

import zio.http._
import zio.http.codec.PathCodec._
import zio.http.endpoint.openapi._

/**
 * From Routes to Declarative Endpoints — 5. Serve Swagger UI
 *
 * Serves the movie API together with its OpenAPI document and Swagger UI.
 */
object Concept5SwaggerUIExample extends ZIOAppDefault {

  // Setup from section 3: the implemented endpoints
  val movieRoutes: Routes[MovieRepo, Nothing] =
    Routes(
      MovieEndpoints.listMovies.implement(year => ZIO.serviceWithZIO[MovieRepo](_.list(year))),
      MovieEndpoints.getMovie.implement(id => ZIO.serviceWithZIO[MovieRepo](_.get(id))),
      MovieEndpoints.createMovie.implement(newMovie => ZIO.serviceWithZIO[MovieRepo](_.add(newMovie))),
    )

  // Setup from section 4: the OpenAPI document
  val openAPI =
    OpenAPIGen.fromEndpoints(
      title = "Movie API",
      version = "1.0",
      MovieEndpoints.listMovies,
      MovieEndpoints.getMovie,
      MovieEndpoints.createMovie,
    )

  val swaggerRoutes: Routes[Any, Response] =
    SwaggerUI.routes("docs" / "openapi", openAPI)

  val app: Routes[MovieRepo, Response] =
    movieRoutes ++ swaggerRoutes

  def run = Server.serve(app).provide(Server.default, MovieRepo.layer)
}
