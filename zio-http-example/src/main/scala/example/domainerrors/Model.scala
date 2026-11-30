//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"

package example.domainerrors

import zio._

case class Book(id: Int, title: String)

sealed trait BookError
case class BookNotFound(id: Int) extends BookError
case class BookOnLoan(id: Int)   extends BookError

object BookRepo {
  private val books = Map(
    1 -> Book(1, "Zionomicon"),
    2 -> Book(2, "Functional Programming in Scala"),
  )

  private val onLoan = Set(2)

  def find(id: Int): IO[BookNotFound, Book] =
    ZIO.fromOption(books.get(id)).orElseFail(BookNotFound(id))

  def borrow(id: Int): IO[BookError, Book] =
    find(id).flatMap { book =>
      if (onLoan.contains(id)) ZIO.fail(BookOnLoan(id))
      else ZIO.succeed(book)
    }
}
