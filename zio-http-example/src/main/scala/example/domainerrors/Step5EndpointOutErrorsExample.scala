//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
// Run from this folder:  scala-cli run Step5EndpointOutErrorsExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.domainerrors.Step5EndpointOutErrorsExample"

package example.domainerrors

import zio._

import zio.schema.{DeriveSchema, Schema}

import zio.http._
import zio.http.codec._
import zio.http.endpoint._

/**
 * Map Domain Errors to HTTP Responses — Declare Errors on an Endpoint with
 * outErrors
 *
 * The endpoint declares one error codec per `BookError` case, so the handler
 * fails with `BookError` and zio-http writes the status code and a JSON body.
 */
object Step5EndpointOutErrorsExample extends ZIOAppDefault {

  implicit val bookSchema: Schema[Book]             = DeriveSchema.gen
  implicit val notFoundSchema: Schema[BookNotFound] = DeriveSchema.gen
  implicit val onLoanSchema: Schema[BookOnLoan]     = DeriveSchema.gen

  val borrowBook: Endpoint[Int, Int, BookError, Book, AuthType.None] =
    Endpoint(Method.POST / "books" / int("id") / "borrow")
      .out[Book]
      .outErrors[BookError](
        HttpCodec.error[BookNotFound](Status.NotFound),
        HttpCodec.error[BookOnLoan](Status.Conflict),
      )

  val borrowBookEither: Endpoint[Int, Int, Either[BookOnLoan, BookNotFound], Book, AuthType.None] =
    Endpoint(Method.POST / "books" / int("id") / "borrow")
      .out[Book]
      .outError[BookNotFound](Status.NotFound)
      .outError[BookOnLoan](Status.Conflict)

  val endpointApp: Routes[Any, Response] =
    Routes(borrowBook.implement(id => BookRepo.borrow(id)))

  def run = Server.serve(endpointApp).provide(Server.default)
}
