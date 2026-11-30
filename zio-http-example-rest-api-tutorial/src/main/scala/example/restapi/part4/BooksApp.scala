//> using scala 2.13.18
//> using dep dev.zio::zio-http:3.12.0
// Run from this folder:  scala-cli run BooksApp.scala
// Or from zio-http-example-rest-api-tutorial:  sbt "runMain example.restapi.part4.BooksApp"

package example.restapi.part4

import zio._
import zio.http._
import zio.schema.{DeriveSchema, Schema}

/**
 * Build Your First REST API — Part 4: A Books Service
 *
 * Moves the books into a `BookRepo` service backed by a `Ref`, provides it with
 * a `ZLayer`, and saves the books that `POST /books` creates.
 */
final case class Book(id: Int, title: String, author: String, year: Int)

object Book {
  implicit val schema: Schema[Book] = DeriveSchema.gen[Book]
}

final case class NewBook(title: String, author: String, year: Int)

object NewBook {
  implicit val schema: Schema[NewBook] = DeriveSchema.gen[NewBook]
}

trait BookRepo {
  def all: UIO[List[Book]]
  def get(id: Int): UIO[Option[Book]]
  def add(newBook: NewBook): UIO[Book]
}

final case class InMemoryBookRepo(books: Ref[Map[Int, Book]]) extends BookRepo {

  def all: UIO[List[Book]] =
    books.get.map(_.values.toList.sortBy(_.id))

  def get(id: Int): UIO[Option[Book]] =
    books.get.map(_.get(id))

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

  val routes: Routes[BookRepo, Response] =
    Routes(
      Method.GET / "health"            -> handler(Response.text("OK")),
      Method.GET / "books"             -> handler { (req: Request) =>
        val author = req.queryParam("author")
        val limit  = req.queryOrElse[Int]("limit", 10)
        ZIO.serviceWithZIO[BookRepo](_.all).map { books =>
          val matching = books.filter(book => author.forall(_ == book.author)).take(limit)
          jsonResponse(Status.Ok, matching)
        }
      },
      Method.GET / "books" / int("id") -> handler { (id: Int, _: Request) =>
        ZIO.serviceWithZIO[BookRepo](_.get(id)).map {
          case Some(book) => jsonResponse(Status.Ok, book)
          case None       => Response.notFound
        }
      },
      Method.POST / "books"            -> handler { (req: Request) =>
        for {
          newBook <- req.body.asJson[NewBook].orElseFail(Response.badRequest)
          book    <- ZIO.serviceWithZIO[BookRepo](_.add(newBook))
        } yield jsonResponse(Status.Created, book)
      },
    )

  def run = Server.serve(routes).provide(Server.default, InMemoryBookRepo.layer)
}
