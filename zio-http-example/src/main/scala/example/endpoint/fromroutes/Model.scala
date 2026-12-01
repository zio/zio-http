//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"

package example.endpoint.fromroutes

import zio._

import zio.schema.{DeriveSchema, Schema}

/**
 * From Routes to Declarative Endpoints — the movie catalog shared by every
 * example of the tutorial: the data types and an in-memory repository.
 */
final case class Movie(id: Int, title: String, year: Int)

object Movie {
  implicit val schema: Schema[Movie] = DeriveSchema.gen[Movie]
}

final case class NewMovie(title: String, year: Int)

object NewMovie {
  implicit val schema: Schema[NewMovie] = DeriveSchema.gen[NewMovie]
}

final case class MovieNotFound(id: Int)

object MovieNotFound {
  implicit val schema: Schema[MovieNotFound] = DeriveSchema.gen[MovieNotFound]
}

final class MovieRepo(movies: Ref[Map[Int, Movie]]) {

  def list(year: Option[Int]): UIO[List[Movie]] =
    movies.get.map(_.values.toList.sortBy(_.id).filter(movie => year.forall(_ == movie.year)))

  def get(id: Int): IO[MovieNotFound, Movie] =
    movies.get.flatMap(all => ZIO.fromOption(all.get(id)).orElseFail(MovieNotFound(id)))

  def add(newMovie: NewMovie): UIO[Movie] =
    movies.modify { all =>
      val movie = Movie(all.size + 1, newMovie.title, newMovie.year)
      (movie, all + (movie.id -> movie))
    }
}

object MovieRepo {
  val layer: ULayer[MovieRepo] =
    ZLayer(
      Ref
        .make(
          Map(
            1 -> Movie(1, "Spirited Away", 2001),
            2 -> Movie(2, "Arrival", 2016),
            3 -> Movie(3, "Parasite", 2019),
          ),
        )
        .map(new MovieRepo(_)),
    )
}
