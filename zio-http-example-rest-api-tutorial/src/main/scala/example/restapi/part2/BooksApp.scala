//> using scala 2.13.18
//> using dep dev.zio::zio-http:3.12.0
// Run from this folder:  scala-cli run BooksApp.scala
// Or from zio-http-example-rest-api-tutorial:  sbt "runMain example.restapi.part2.BooksApp"

package example.restapi.part2

import zio._
import zio.http._

/**
 * Build Your First REST API — Part 2: Path and Query Parameters
 *
 * Lists books from a fixed list, filters them with the `author` and `limit`
 * query parameters, and looks one book up by the `id` in its path.
 */
final case class Book(id: Int, title: String, author: String, year: Int)

object BooksApp extends ZIOAppDefault {

  val books: List[Book] =
    List(
      Book(1, "Dune", "Frank Herbert", 1965),
      Book(2, "Neuromancer", "William Gibson", 1984),
      Book(3, "Count Zero", "William Gibson", 1986),
    )

  def describe(book: Book): String =
    s"${book.id}: ${book.title} by ${book.author} (${book.year})"

  val routes: Routes[Any, Response] =
    Routes(
      Method.GET / "health"            -> handler(Response.text("OK")),
      Method.GET / "books"             -> handler { (req: Request) =>
        val author   = req.queryParam("author")
        val limit    = req.queryOrElse[Int]("limit", 10)
        val matching = books.filter(book => author.forall(_ == book.author)).take(limit)
        Response.text(matching.map(describe).mkString("\n"))
      },
      Method.GET / "books" / int("id") -> handler { (id: Int, _: Request) =>
        books.find(_.id == id) match {
          case Some(book) => Response.text(describe(book))
          case None       => Response.notFound
        }
      },
    )

  def run = Server.serve(routes).provide(Server.default)
}
