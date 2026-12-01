//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala

package example.endpoint.fromroutes

import zio.http._
import zio.http.codec._
import zio.http.endpoint._

/**
 * From Routes to Declarative Endpoints — the three endpoints of the movie API,
 * shared by the server, the OpenAPI document and the client.
 */
object MovieEndpoints {

  val listMovies =
    Endpoint(Method.GET / "movies")
      .query(HttpCodec.query[Int]("year").optional ?? Doc.p("Only movies released in this year."))
      .out[List[Movie]](Doc.p("The movies, ordered by id.")) ?? Doc.p("Lists the movies in the catalog.")

  val getMovie =
    Endpoint(Method.GET / "movies" / int("id"))
      .out[Movie](Doc.p("The movie with this id."))
      .outError[MovieNotFound](Status.NotFound, Doc.p("No movie has this id.")) ?? Doc.p("Returns one movie.")

  val createMovie =
    Endpoint(Method.POST / "movies")
      .in[NewMovie](Doc.p("The title and release year of the new movie."))
      .out[Movie](Status.Created, Doc.p("The stored movie, with its new id.")) ?? Doc.p("Adds a movie to the catalog.")
}
