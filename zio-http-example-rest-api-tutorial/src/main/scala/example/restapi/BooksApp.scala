//> using scala 2.13.18
//> using dep dev.zio::zio-http:3.12.0
// Run from this folder:  scala-cli run BooksApp.scala
// Or from zio-http-example-rest-api-tutorial:  sbt "runMain example.restapi.BooksApp"

package example.restapi

import zio._
import zio.http._
import zio.schema.{DeriveSchema, Schema}

/**
 * Build Your First REST API — Part 5: Error Responses (the finished app)
 *
 * Turns every failure into a JSON error response: an unknown book id becomes a
 * 404, and a malformed `limit` query parameter or request body becomes a 400.
 */
final case class Book(id: Int, title: String, author: String, year: Int)

object Book {
  implicit val schema: Schema[Book] = DeriveSchema.gen[Book]
}

final case class NewBook(title: String, author: String, year: Int)

object NewBook {
  implicit val schema: Schema[NewBook] = DeriveSchema.gen[NewBook]
}

final case class ApiError(message: String)

object ApiError {
  implicit val schema: Schema[ApiError] = DeriveSchema.gen[ApiError]
}

final case class BookNotFound(id: Int)

trait BookRepo {
  def all: UIO[List[Book]]
  def get(id: Int): IO[BookNotFound, Book]
  def add(newBook: NewBook): UIO[Book]
}

final case class InMemoryBookRepo(books: Ref[Map[Int, Book]]) extends BookRepo {

  def all: UIO[List[Book]] =
    books.get.map(_.values.toList.sortBy(_.id))

  def get(id: Int): IO[BookNotFound, Book] =
    books.get.flatMap(current => ZIO.fromOption(current.get(id)).orElseFail(BookNotFound(id)))

  def add(newBook: NewBook): UIO[Book] =
    books.modify { current =>
      val id   = if (current.isEmpty) 1 else current.keys.max + 1
      val book = Book(id, newBook.title, newBook.author, newBook.year)
      (book, current + (id -> book))
    }
}

object InMemoryBookRepo {

  val initialBooks: List[Book] =
    List(
      Book(1, "Dune", "Frank Herbert", 1965),
      Book(2, "Neuromancer", "William Gibson", 1984),
      Book(3, "Count Zero", "William Gibson", 1986),
    )

  val layer: ULayer[BookRepo] =
    ZLayer.fromZIO(
      Ref.make(initialBooks.map(book => book.id -> book).toMap).map(InMemoryBookRepo(_)),
    )
}

object BooksApp extends ZIOAppDefault {

  def jsonResponse[A](status: Status, value: A)(implicit schema: Schema[A]): Response =
    Response(status, body = Body.json(value)).contentType(MediaType.application.json)

  def errorResponse(status: Status, message: String): Response =
    jsonResponse(status, ApiError(message))

  val routes: Routes[BookRepo, Response] =
    Routes(
      Method.GET / "health"            -> handler(Response.text("OK")),
      Method.GET / "books"             -> handler { (req: Request) =>
        val author = req.queryParam("author")
        for {
          limit <- ZIO
            .fromEither(req.query[Option[Int]]("limit"))
            .orElseFail(errorResponse(Status.BadRequest, "limit must be a whole number"))
          books <- ZIO.serviceWithZIO[BookRepo](_.all)
          matching = books.filter(book => author.forall(_ == book.author)).take(limit.getOrElse(10))
        } yield jsonResponse(Status.Ok, matching)
      },
      Method.GET / "books" / int("id") -> handler { (id: Int, _: Request) =>
        ZIO
          .serviceWithZIO[BookRepo](_.get(id))
          .mapBoth(
            notFound => errorResponse(Status.NotFound, s"No book with id ${notFound.id}"),
            book => jsonResponse(Status.Ok, book),
          )
      },
      Method.POST / "books"            -> handler { (req: Request) =>
        for {
          newBook <- req.body
            .asJson[NewBook]
            .orElseFail(errorResponse(Status.BadRequest, "body must be a JSON book with title, author and year"))
          book    <- ZIO.serviceWithZIO[BookRepo](_.add(newBook))
        } yield jsonResponse(Status.Created, book)
      },
    )

  def run = Server.serve(routes).provide(Server.default, InMemoryBookRepo.layer)
}
