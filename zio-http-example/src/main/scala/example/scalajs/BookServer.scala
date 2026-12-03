//> using scala 2.13.18
//> using dep "dev.zio::zio-http::3.12.0"
//> using file BookApi.scala
// Runs on the JVM. Serves the book API on port 8080 and the page that loads main.js on port 3000.
// Run from this folder:  scala-cli run BookServer.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.scalajs.BookServer"

package example.scalajs

import java.io.File

import zio._

import zio.http.Header.{AccessControlAllowOrigin, Origin}
import zio.http.Middleware.{CorsConfig, cors}
import zio.http._
import zio.http.template._

object BookServer extends ZIOAppDefault {

  private val books = Map(
    1 -> Book(1, "Programming in Scala", "Martin Odersky"),
    2 -> Book(2, "Functional Programming in Scala", "Michael Pilquist"),
  )

  val corsConfig: CorsConfig =
    CorsConfig(
      allowedOrigin = {
        case origin @ Origin.Value("http", "localhost", Some(3000)) =>
          Some(AccessControlAllowOrigin.Specific(origin))
        case _                                                      => None
      },
    )

  val api: Routes[Any, Response] =
    Routes(
      BookApi.getBook.implement { id =>
        ZIO.fromOption(books.get(id)).orElseFail(s"No book with id $id")
      },
    ) @@ cors(corsConfig)

  val page: Routes[Any, Response] =
    Routes(
      Method.GET / ""        -> handler(Response.html(html(body(script(srcAttr := "/main.js"))))),
      Method.GET / "main.js" -> Handler.fromFile(new File("main.js")).orDie,
    )

  val run =
    Server.serve(api).provide(Server.defaultWithPort(8080)) <&>
      Server.serve(page).provide(Server.defaultWithPort(3000))
}
