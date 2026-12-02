//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file TodoEndpoints.scala
// Run from this folder:  scala-cli run TodoServer.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.cliclient.TodoServer"

package example.cliclient

import zio._

import zio.http._

/**
 * Build a Command-Line Client from Your Endpoints — The Endpoints to Expose
 *
 * Serves the to-do endpoints on port 8080 from an in-memory map that starts
 * with two items.
 */
object TodoServer extends ZIOAppDefault {
  val apiKey = "let-me-in"

  def routes(store: Ref[Map[Int, Todo]]): Routes[Any, Response] =
    Routes(
      TodoEndpoints.getTodo.implement { id =>
        store.get.flatMap(todos => ZIO.fromOption(todos.get(id)).orElseFail(s"No to-do item with ID $id"))
      },
      TodoEndpoints.deleteTodo.implement { case (id, key) =>
        if (key != apiKey) ZIO.fail("Wrong API key")
        else store.update(_ - id).as(s"Deleted to-do item $id")
      },
      TodoEndpoints.listTodos.implement { done =>
        store.get.map(_.values.filter(_.done == done).toList.sortBy(_.id))
      },
    )

  val run =
    for {
      store <- Ref.make(Map(1 -> Todo(1, "Write the guide", done = false), 2 -> Todo(2, "Run the examples", done = true)))
      _     <- Server.serve(routes(store)).provide(Server.default)
    } yield ()
}
