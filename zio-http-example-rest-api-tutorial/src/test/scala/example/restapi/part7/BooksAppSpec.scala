//> using scala 2.13.18
//> using dep dev.zio::zio-http:3.12.0
//> using dep com.h2database:h2:2.5.252
//> using dep dev.zio::zio-test:2.1.26
//> using dep dev.zio::zio-test-sbt:2.1.26
//> using file ../../../../../main/scala/example/restapi/part7/BooksApp.scala
// Run from this folder:  scala-cli test BooksAppSpec.scala
// Or from zio-http-example-rest-api-tutorial:  sbt "testOnly example.restapi.part7.BooksAppSpec"

package example.restapi.part7

import java.util.UUID

import zio._
import zio.http._
import zio.test._

/**
 * Build Your First REST API — Part 7: Store the Books in a Database
 *
 * The tests from part 6, run against the JDBC repository. Each test gets its
 * own in-memory H2 database, so every test starts with the same three books.
 */
object BooksAppSpec extends ZIOSpecDefault {

  val testDbConfig: ULayer[DbConfig] =
    ZLayer.fromZIO(
      ZIO.succeed(DbConfig(s"jdbc:h2:mem:books-${UUID.randomUUID()}", "sa", Config.Secret(""))),
    )

  def spec =
    suite("BooksApp with H2")(
      test("GET /books/1 returns Dune") {
        for {
          response <- BooksApp.routes.runZIO(Request.get("/books/1"))
          book     <- response.body.asJson[Book]
        } yield assertTrue(
          response.status == Status.Ok,
          book.title == "Dune",
        )
      },
      test("GET /books/42 returns 404 Not Found") {
        for {
          response <- BooksApp.routes.runZIO(Request.get("/books/42"))
          error    <- response.body.asJson[ApiError]
        } yield assertTrue(
          response.status == Status.NotFound,
          error.message == "No book with id 42",
        )
      },
      test("POST /books saves a new book") {
        val newBook = NewBook("Snow Crash", "Neal Stephenson", 1992)
        for {
          created <- BooksApp.routes.runZIO(Request.post("/books", Body.json(newBook)))
          book    <- created.body.asJson[Book]
          fetched <- BooksApp.routes.runZIO(Request.get(s"/books/${book.id}"))
        } yield assertTrue(
          created.status == Status.Created,
          book.id == 4,
          fetched.status == Status.Ok,
        )
      },
      test("GET /books?limit=abc returns 400 Bad Request") {
        val request = Request.get((URL.root / "books").addQueryParam("limit", "abc"))
        for {
          response <- BooksApp.routes.runZIO(request)
        } yield assertTrue(response.status == Status.BadRequest)
      },
    ).provide(JdbcBookRepo.layer, ConnectionPool.layer, testDbConfig, Scope.default)
}
