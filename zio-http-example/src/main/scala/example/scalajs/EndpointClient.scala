//> using scala 2.13.18
//> using platform js
//> using jsVersion 1.23.0
//> using dep "dev.zio::zio-http::3.12.0"
//> using file BookApi.scala
// A Scala.js program that calls BookApi.getBook through an EndpointExecutor. Link it to main.js from this folder:
//   scala-cli --power package --js --js-cli-on-jvm EndpointClient.scala -o main.js -f
// then run BookServer and open http://localhost:3000 with the browser console open.

package example.scalajs

import zio._

import zio.http._
import zio.http.endpoint.EndpointExecutor

object EndpointClient extends ZIOAppDefault {

  val program: ZIO[Client & Scope, String, Unit] =
    for {
      client <- ZIO.service[Client]
      executor = EndpointExecutor(client, url"http://localhost:8080")
      book    <- executor(BookApi.getBook(1))
      _       <- Console.printLine(s"Fetched: $book").orDie
      missing <- executor(BookApi.getBook(42)).either
      _       <- Console.printLine(s"Book 42: $missing").orDie
    } yield ()

  val run = ZIO.scoped(program).provide(Client.default)
}
