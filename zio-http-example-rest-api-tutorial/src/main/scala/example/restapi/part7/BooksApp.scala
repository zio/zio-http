//> using scala 2.13.18
//> using dep dev.zio::zio-http:3.12.0
//> using dep com.h2database:h2:2.5.252
// Run from this folder:  scala-cli run BooksApp.scala
// Or from zio-http-example-rest-api-tutorial:  sbt "runMain example.restapi.part7.BooksApp"

package example.restapi.part7

import java.sql.{PreparedStatement, ResultSet, Statement}
import javax.sql.DataSource

import scala.util.Using

import zio._
import zio.http._
import zio.schema.{DeriveSchema, Schema}

import org.h2.jdbcx.JdbcConnectionPool

/**
 * Build Your First REST API — Part 7: Store the Books in a Database
 *
 * The finished app from part 5, with the books stored in an embedded H2
 * database instead of a Ref. The routes are unchanged; only the BookRepo
 * implementation and the layers given to `provide` are new.
 */
final case class Book(id: Int, title: String, author: String, year: Int)

object Book {
  implicit val schema: Schema[Book] = DeriveSchema.gen[Book]
}

final case class NewBook(title: String, author: String, year: Int)

object NewBook {
  implicit val schema: Schema[NewBook] = DeriveSchema.gen[NewBook]
}

final case class ApiError(message: String)

object ApiError {
  implicit val schema: Schema[ApiError] = DeriveSchema.gen[ApiError]
}

final case class BookNotFound(id: Int)

trait BookRepo {
  def all: UIO[List[Book]]
  def get(id: Int): IO[BookNotFound, Book]
  def add(newBook: NewBook): UIO[Book]
}

final case class DbConfig(url: String, user: String, password: Config.Secret)

object DbConfig {

  val config: Config[DbConfig] =
    (Config.string("url").withDefault("jdbc:h2:./books") ++
      Config.string("user").withDefault("sa") ++
      Config.secret("password").withDefault(Config.Secret(""))).nested("db").map { case (url, user, password) =>
      DbConfig(url, user, password)
    }

  val layer: Layer[Config.Error, DbConfig] =
    ZLayer.fromZIO(ZIO.config(config))
}

object ConnectionPool {

  val layer: RLayer[DbConfig, DataSource] =
    ZLayer.scoped {
      for {
        config <- ZIO.service[DbConfig]
        pool   <- ZIO.acquireRelease(
          ZIO.attemptBlocking(JdbcConnectionPool.create(config.url, config.user, config.password.stringValue)),
        )(pool => ZIO.succeed(pool.dispose()))
      } yield pool
    }
}

final case class JdbcBookRepo(dataSource: DataSource) extends BookRepo {

  def all: UIO[List[Book]] =
    withStatement("SELECT id, title, author, published_year FROM books ORDER BY id") { statement =>
      readBooks(statement.executeQuery())
    }

  def get(id: Int): IO[BookNotFound, Book] =
    withStatement("SELECT id, title, author, published_year FROM books WHERE id = ?") { statement =>
      statement.setInt(1, id)
      readBooks(statement.executeQuery()).headOption
    }.someOrFail(BookNotFound(id))

  def add(newBook: NewBook): UIO[Book] =
    withStatement("INSERT INTO books (title, author, published_year) VALUES (?, ?, ?)") { statement =>
      statement.setString(1, newBook.title)
      statement.setString(2, newBook.author)
      statement.setInt(3, newBook.year)
      statement.executeUpdate()
      val keys = statement.getGeneratedKeys()
      keys.next()
      Book(keys.getInt(1), newBook.title, newBook.author, newBook.year)
    }

  def createTable: UIO[Unit] =
    withStatement(
      "CREATE TABLE IF NOT EXISTS books (" +
        "id INT AUTO_INCREMENT PRIMARY KEY, title VARCHAR(255) NOT NULL, " +
        "author VARCHAR(255) NOT NULL, published_year INT NOT NULL)",
    )(_.execute()).unit

  private def withStatement[A](sql: String)(use: PreparedStatement => A): UIO[A] =
    ZIO.attemptBlocking {
      Using.resource(dataSource.getConnection()) { connection =>
        Using.resource(connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS))(use)
      }
    }.orDie

  private def readBooks(rows: ResultSet): List[Book] = {
    val books = List.newBuilder[Book]
    while (rows.next())
      books += Book(rows.getInt("id"), rows.getString("title"), rows.getString("author"), rows.getInt("published_year"))
    books.result()
  }
}

object JdbcBookRepo {

  val initialBooks: List[NewBook] =
    List(
      NewBook("Dune", "Frank Herbert", 1965),
      NewBook("Neuromancer", "William Gibson", 1984),
      NewBook("Count Zero", "William Gibson", 1986),
    )

  val layer: URLayer[DataSource, BookRepo] =
    ZLayer.fromZIO {
      for {
        dataSource <- ZIO.service[DataSource]
        repo = JdbcBookRepo(dataSource)
        _     <- repo.createTable
        books <- repo.all
        _     <- ZIO.foreachDiscard(initialBooks)(repo.add).when(books.isEmpty)
      } yield repo
    }
}

object BooksApp extends ZIOAppDefault {

  def jsonResponse[A](status: Status, value: A)(implicit schema: Schema[A]): Response =
    Response(status, body = Body.json(value)).contentType(MediaType.application.json)

  def errorResponse(status: Status, message: String): Response =
    jsonResponse(status, ApiError(message))

  val routes: Routes[BookRepo, Response] =
    Routes(
      Method.GET / "health"            -> handler(Response.text("OK")),
      Method.GET / "books"             -> handler { (req: Request) =>
        val author = req.queryParam("author")
        for {
          limit <- ZIO
            .fromEither(req.query[Option[Int]]("limit"))
            .orElseFail(errorResponse(Status.BadRequest, "limit must be a whole number"))
          books <- ZIO.serviceWithZIO[BookRepo](_.all)
          matching = books.filter(book => author.forall(_ == book.author)).take(limit.getOrElse(10))
        } yield jsonResponse(Status.Ok, matching)
      },
      Method.GET / "books" / int("id") -> handler { (id: Int, _: Request) =>
        ZIO
          .serviceWithZIO[BookRepo](_.get(id))
          .mapBoth(
            notFound => errorResponse(Status.NotFound, s"No book with id ${notFound.id}"),
            book => jsonResponse(Status.Ok, book),
          )
      },
      Method.POST / "books"            -> handler { (req: Request) =>
        for {
          newBook <- req.body
            .asJson[NewBook]
            .orElseFail(errorResponse(Status.BadRequest, "body must be a JSON book with title, author and year"))
          book    <- ZIO.serviceWithZIO[BookRepo](_.add(newBook))
        } yield jsonResponse(Status.Created, book)
      },
    )

  def run =
    Server.serve(routes).provide(Server.default, JdbcBookRepo.layer, ConnectionPool.layer, DbConfig.layer)
}
