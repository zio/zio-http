//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-http-cli:3.12.0"
//> using file TodoEndpoints.scala
// Run from this folder:  scala-cli run Step7SameCommandNameExample.scala -- --help
// Or from the repository root:  sbt "zioHttpExample/runMain example.cliclient.Step7SameCommandNameExample --help"

package example.cliclient

import zio._
import zio.cli._

import zio.http.endpoint.cli._

/**
 * Build a Command-Line Client from Your Endpoints — When Two Endpoints Get the
 * Same Name
 *
 * Adds the list endpoint, whose command gets the same name as the command of
 * the get endpoint.
 */
object Step7SameCommandNameExample extends ZIOCliDefault {
  val cliApp =
    HttpCliApp
      .fromEndpoints(
        name = "todo",
        version = "1.0.0",
        summary = HelpDoc.Span.text("Read and delete to-do items"),
        endpoints = Chunk(TodoEndpoints.getTodo, TodoEndpoints.deleteTodo, TodoEndpoints.listTodos),
        host = "localhost",
        port = 8080,
      )
      .cliApp
}
