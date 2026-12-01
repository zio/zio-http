//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file generated
// Run from this folder:  scala-cli run BookstoreServer.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.smithy.BookstoreServer"

package example.smithy

import zio._

import zio.http._

import example.smithy.generated.Endpoints
import example.smithy.generated.component._

/**
 * Generate Endpoints from a Smithy Model — Implement and Serve the Generated
 * Endpoints
 *
 * Implements the endpoints that `GenerateBookstoreEndpoints` generated from
 * `bookstore.smithy`, keeps the books in a `Ref`, and serves them on port
 * 8080.
 */
object BookstoreServer extends ZIOAppDefault {

  def routes(books: Ref[Map[String, Book]]): Routes[Any, Response] =
    Routes(
      Endpoints.getBook.implement { (id: String) =>
        books.get.flatMap { all =>
          ZIO.fromOption(all.get(id)).orElseFail(BookNotFound(s"No book with ID $id"))
        }
      },
      Endpoints.searchBooks.implement { (author: String) =>
        books.get.map { all =>
          BookList(Chunk.fromIterable(all.values.filter(_.author == author)))
        }
      },
      Endpoints.createBook.implement { (input: CreateBookInput) =>
        books.modify { all =>
          val id   = (all.size + 1).toString
          val book = Book(id = id, title = input.title, author = input.author, publishedYear = input.publishedYear)
          (book, all + (id -> book))
        }
      },
    )

  val initialBooks: Map[String, Book] =
    Map("1" -> Book(id = "1", title = "Zionomicon", author = "John De Goes", publishedYear = None))

  def run =
    for {
      books <- Ref.make(initialBooks)
      _     <- Server.serve(routes(books)).provide(Server.default)
    } yield ()
}
