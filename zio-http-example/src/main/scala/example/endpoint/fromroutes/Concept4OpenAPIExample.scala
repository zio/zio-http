//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
//> using file MovieEndpoints.scala
// Run from this folder:  scala-cli run Concept4OpenAPIExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.endpoint.fromroutes.Concept4OpenAPIExample"

package example.endpoint.fromroutes

import zio._

import zio.http.endpoint.openapi._

/**
 * From Routes to Declarative Endpoints — 4. Generate the OpenAPI Document
 *
 * Generates the OpenAPI document of the movie API from its endpoints and
 * prints it.
 */
object Concept4OpenAPIExample extends ZIOAppDefault {

  val openAPI =
    OpenAPIGen.fromEndpoints(
      title = "Movie API",
      version = "1.0",
      MovieEndpoints.listMovies,
      MovieEndpoints.getMovie,
      MovieEndpoints.createMovie,
    )

  def run = Console.printLine(openAPI.toJsonPretty)
}
