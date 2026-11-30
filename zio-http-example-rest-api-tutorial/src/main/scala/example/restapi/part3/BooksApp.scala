//> using scala 2.13.18
//> using dep dev.zio::zio-http:3.12.0
// Run from this folder:  scala-cli run BooksApp.scala
// Or from zio-http-example-rest-api-tutorial:  sbt "runMain example.restapi.part3.BooksApp"

package example.restapi.part3

import zio._
import zio.http._
import zio.schema.{DeriveSchema, Schema}

/**
 * Build Your First REST API — Part 3: JSON Bodies
 *
 * Answers with JSON instead of text, and reads a new book from the JSON body of
 * `POST /books`. The new book is not saved yet: part 4 adds storage.
 */
final case class Book(id: Int, title: String, author: String, year: Int)

object Book {
  implicit val schema: Schema[Book] = DeriveSchema.gen[Book]
}

final case class NewBook(title: String, author: String, year: Int)

object NewBook {
  implicit val schema: Schema[NewBook] = DeriveSchema.gen[NewBook]
}

object BooksApp extends ZIOAppDefault {

  val books: List[Book] =
    List(
      Book(1, "Dune", "Frank Herbert", 1965),
      Book(2, "Neuromancer", "William Gibson", 1984),
      Book(3, "Count Zero", "William Gibson", 1986),
    )

  def jsonResponse[A](status: Status, value: A)(implicit schema: Schema[A]): Response =
    Response(status, body = Body.json(value)).contentType(MediaType.application.json)

  val routes: Routes[Any, Response] =
    Routes(
      Method.GET / "health"            -> handler(Response.text("OK")),
      Method.GET / "books"             -> handler { (req: Request) =>
        val author   = req.queryParam("author")
        val limit    = req.queryOrElse[Int]("limit", 10)
        val matching = books.filter(book => author.forall(_ == book.author)).take(limit)
        jsonResponse(Status.Ok, matching)
      },
      Method.GET / "books" / int("id") -> handler { (id: Int, _: Request) =>
        books.find(_.id == id) match {
          case Some(book) => jsonResponse(Status.Ok, book)
          case None       => Response.notFound
        }
      },
      Method.POST / "books"            -> handler { (req: Request) =>
        for {
          newBook <- req.body.asJson[NewBook].orElseFail(Response.badRequest)
          book = Book(books.size + 1, newBook.title, newBook.author, newBook.year)
        } yield jsonResponse(Status.Created, book)
      },
    )

  def run = Server.serve(routes).provide(Server.default)
}
