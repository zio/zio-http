//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"

package example.cliclient

import zio.schema._

import zio.http._
import zio.http.codec._
import zio.http.endpoint._

/**
 * Build a Command-Line Client from Your Endpoints — The Endpoints to Expose
 *
 * The to-do item model and the three endpoints that the server implements and
 * the command-line apps call.
 */
final case class Todo(id: Int, title: String, done: Boolean)

object Todo {
  implicit val schema: Schema[Todo] = DeriveSchema.gen[Todo]
}

object TodoEndpoints {
  val getTodo =
    Endpoint(Method.GET / "todos" / int("id"))
      .out[Todo]
      .outError[String](Status.NotFound) ?? Doc.p("Get a to-do item by its ID")

  val deleteTodo =
    Endpoint(Method.DELETE / "todos" / int("id"))
      .header(HttpCodec.headerAs[String]("x-api-key"))
      .out[String]
      .outError[String](Status.Forbidden) ?? Doc.p("Delete a to-do item")

  val listTodos =
    Endpoint(Method.GET / "todos")
      .query(HttpCodec.query[Boolean]("done"))
      .out[List[Todo]] ?? Doc.p("List to-do items")
}
