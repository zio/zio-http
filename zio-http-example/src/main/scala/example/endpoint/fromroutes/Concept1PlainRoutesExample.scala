//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Model.scala
// Run from this folder:  scala-cli run Concept1PlainRoutesExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.endpoint.fromroutes.Concept1PlainRoutesExample"

package example.endpoint.fromroutes

import zio._

import zio.schema.codec.JsonCodec.schemaBasedBinaryCodec

import zio.http._

/**
 * From Routes to Declarative Endpoints — 1. The Starting Point: A Plain Routes
 * App
 *
 * The movie API written with plain routes and handlers: each handler reads the
 * request and builds the response by hand.
 */
object Concept1PlainRoutesExample extends ZIOAppDefault {

  val plainRoutes: Routes[MovieRepo, Response] =
    Routes(
      Method.GET / "movies"               -> handler { (req: Request) =>
        val year = req.query[Int]("year").toOption
        ZIO.serviceWithZIO[MovieRepo](_.list(year)).map(movies => Response(body = Body.from(movies)))
      },
      Method.GET / "movies" / int("id")   -> handler { (id: Int, _: Request) =>
        ZIO
          .serviceWithZIO[MovieRepo](_.get(id))
          .mapBoth(
            notFound => Response.notFound(s"No movie with id ${notFound.id}"),
            movie => Response(body = Body.from(movie)),
          )
      },
      Method.POST / "movies"              -> handler { (req: Request) =>
        for {
          newMovie <- req.body.to[NewMovie].orElseFail(Response.badRequest("Invalid movie"))
          movie    <- ZIO.serviceWithZIO[MovieRepo](_.add(newMovie))
        } yield Response(status = Status.Created, body = Body.from(movie))
      },
    )

  def run = Server.serve(plainRoutes).provide(Server.default, MovieRepo.layer)
}
