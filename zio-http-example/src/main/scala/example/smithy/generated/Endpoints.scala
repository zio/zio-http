package example.smithy.generated

import zio.http._
import zio.http.codec._
import zio.http.endpoint._

import example.smithy.generated.component._

object Endpoints {
  import zio.http._
  import zio.http.endpoint._
  import zio.http.codec._
  import zio.schema.annotation.fieldName
  @fieldName("SearchBooks") val searchBooks = Endpoint(Method.GET / "books")
    .query(HttpCodec.query[String]("author"))
    .in[Unit](name = "application/json", doc = md"""Returns the books written by the given author.""")
    .out[BookList](status = Status.Ok, doc = md"""Returns the books written by the given author.""")

  @fieldName("CreateBook") val createBook = Endpoint(Method.POST / "books")
    .in[CreateBookInput](name = "application/json", doc = md"""Adds a book to the catalog.""")
    .out[Book](status = Status.Created, doc = md"""Adds a book to the catalog.""")

  @fieldName("GetBook") val getBook = Endpoint(Method.GET / "books" / string("id"))
    .in[Unit](name = "application/json", doc = md"""Returns the book with the given ID.""")
    .out[Book](status = Status.Ok, doc = md"""Returns the book with the given ID.""")
    .outError[BookNotFound](status = Status.NotFound)

}
