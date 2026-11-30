//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
//> using file MovieEndpoints.scala
// Start the server of section 5 first, then, in a second terminal:
// Run from this folder:  scala-cli run Concept6TypedClientExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.endpoint.fromroutes.Concept6TypedClientExample"

package example.endpoint.fromroutes

import zio._

import zio.http._
import zio.http.endpoint._

/**
 * From Routes to Declarative Endpoints — 6. Call the API with a Typed Client
 *
 * Calls the movie API through the same endpoints the server implements.
 */
object Concept6TypedClientExample extends ZIOAppDefault {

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

  def run = ZIO.scoped(clientCalls).provide(Client.default)
}
