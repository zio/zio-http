//> using scala 2.13.18
//> using platform js
//> using jsVersion 1.23.0
//> using dep "dev.zio::zio-http::3.12.0"
//> using file BookApi.scala
// A Scala.js program for the browser. Link it to main.js from this folder:
//   scala-cli --power package --js --js-cli-on-jvm BrowserClient.scala -o main.js -f
// then run BookServer and open http://localhost:3000 with the browser console open.

package example.scalajs

import zio._

import zio.schema.codec.JsonCodec.schemaBasedBinaryCodec

import zio.http._

object BrowserClient extends ZIOAppDefault {

  val program: ZIO[Client, Throwable, Unit] =
    for {
      response <- Client.batched(Request.get("http://localhost:8080/books/1"))
      book     <- response.body.to[Book]
      _        <- Console.printLine(s"Fetched: $book")
    } yield ()

  val run = program.provide(Client.default)
}
