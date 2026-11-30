//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
//> using file MovieEndpoints.scala
// Run from this folder:  scala-cli run CompleteExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.endpoint.fromroutes.CompleteExample"

package example.endpoint.fromroutes

import zio._

import zio.http._
import zio.http.codec.PathCodec._
import zio.http.endpoint._
import zio.http.endpoint.openapi._

/**
 * From Routes to Declarative Endpoints — Putting It Together
 *
 * One program: the server implements the movie endpoints and serves their
 * OpenAPI document and Swagger UI, then a typed client built from the same
 * endpoints calls it. The server keeps running until Ctrl+C.
 */
object CompleteExample extends ZIOAppDefault {

  val movieRoutes: Routes[MovieRepo, Nothing] =
    Routes(
      MovieEndpoints.listMovies.implement(year => ZIO.serviceWithZIO[MovieRepo](_.list(year))),
      MovieEndpoints.getMovie.implement(id => ZIO.serviceWithZIO[MovieRepo](_.get(id))),
      MovieEndpoints.createMovie.implement(newMovie => ZIO.serviceWithZIO[MovieRepo](_.add(newMovie))),
    )

  val openAPI =
    OpenAPIGen.fromEndpoints(
      title = "Movie API",
      version = "1.0",
      MovieEndpoints.listMovies,
      MovieEndpoints.getMovie,
      MovieEndpoints.createMovie,
    )

  val app: Routes[MovieRepo, Response] =
    movieRoutes ++ SwaggerUI.routes("docs" / "openapi", openAPI)

  val clientCalls: ZIO[Client & Scope, Nothing, Unit] =
    for {
      client  <- ZIO.service[Client]
      executor = EndpointExecutor(client, url"http://localhost:8080")
      created <- executor(MovieEndpoints.createMovie(NewMovie("Perfect Days", 2023)))
      _       <- Console.printLine(s"created: $created").orDie
      movies  <- executor(MovieEndpoints.listMovies(Some(2023)))
      _       <- Console.printLine(s"movies from 2023: $movies").orDie
      missing <- executor(MovieEndpoints.getMovie(42)).either
      _       <- Console.printLine(s"movie 42: $missing").orDie
    } yield ()

  val program: ZIO[MovieRepo & Server & Client, Nothing, Unit] =
    for {
      port <- Server.install(app)
      _    <- Console.printLine(s"Swagger UI: http://localhost:$port/docs/openapi").orDie
      _    <- ZIO.scoped(clientCalls)
    } yield ()

  def run = (program *> ZIO.never).provide(Server.default, MovieRepo.layer, Client.default)
}
