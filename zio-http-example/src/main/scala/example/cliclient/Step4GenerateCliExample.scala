//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-http-cli:3.12.0"
//> using file TodoEndpoints.scala
// Run from this folder:  scala-cli run Step4GenerateCliExample.scala -- get-todos --id 1
// Or from the repository root:  sbt "zioHttpExample/runMain example.cliclient.Step4GenerateCliExample get-todos --id 1"

package example.cliclient

import zio._
import zio.cli._

import zio.http.endpoint.cli._

/**
 * Build a Command-Line Client from Your Endpoints — Generating the
 * Command-Line App
 *
 * A command-line app with one command per endpoint, sending its requests to
 * the to-do server on localhost:8080.
 */
object Step4GenerateCliExample extends ZIOCliDefault {
  val cliApp =
    HttpCliApp
      .fromEndpoints(
        name = "todo",
        version = "1.0.0",
        summary = HelpDoc.Span.text("Read and delete to-do items"),
        endpoints = Chunk(TodoEndpoints.getTodo, TodoEndpoints.deleteTodo),
        host = "localhost",
        port = 8080,
      )
      .cliApp
}
