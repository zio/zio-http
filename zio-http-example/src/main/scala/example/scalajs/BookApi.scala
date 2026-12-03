//> using scala 2.13.18
//> using dep "dev.zio::zio-http::3.12.0"
// The types and the endpoint that BookServer (JVM) and the Scala.js clients share.

package example.scalajs

import zio.schema.{DeriveSchema, Schema}

import zio.http._
import zio.http.endpoint.Endpoint

final case class Book(id: Int, title: String, author: String)

object Book {
  implicit val schema: Schema[Book] = DeriveSchema.gen[Book]
}

object BookApi {
  val getBook =
    Endpoint(Method.GET / "books" / int("id"))
      .out[Book]
      .outError[String](Status.NotFound)
}
