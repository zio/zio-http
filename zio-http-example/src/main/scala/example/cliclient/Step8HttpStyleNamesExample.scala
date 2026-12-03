//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-http-cli:3.12.0"
//> using file TodoEndpoints.scala
// Run from this folder:  scala-cli run Step8HttpStyleNamesExample.scala -- "get /todos?done" --done
// Or from the repository root:  sbt 'zioHttpExample/runMain example.cliclient.Step8HttpStyleNamesExample "get /todos?done" --done'

package example.cliclient

import zio._
import zio.cli._

import zio.http.endpoint.cli._

/**
 * Build a Command-Line Client from Your Endpoints — Using HTTP-Style Command
 * Names
 *
 * Names the commands after the HTTP method and path, which keeps the query
 * parameter names in the name and gives every endpoint its own command.
 */
object Step8HttpStyleNamesExample extends ZIOCliDefault {
  val cliApp =
    HttpCliApp
      .fromEndpoints(
        name = "todo",
        version = "1.0.0",
        summary = HelpDoc.Span.text("Read and delete to-do items"),
        endpoints = Chunk(TodoEndpoints.getTodo, TodoEndpoints.deleteTodo, TodoEndpoints.listTodos),
        host = "localhost",
        port = 8080,
        cliStyle = false,
      )
      .cliApp
}
