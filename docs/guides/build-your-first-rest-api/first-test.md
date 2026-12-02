---
id: first-test
title: "Part 6: Your First Test"
sidebar_label: "6. Your First Test"
description: "Test ZIO HTTP routes with ZIO Test by calling them directly with Routes#runZIO, without starting a server."
keywords:
  - "REST API"
  - "Tutorial"
  - "Testing"
  - "ZIO Test"
  - "Routes"
---

So far, we checked every change by starting the server and typing `curl` commands. That works, but it is slow and easy to forget. In this part, we write tests with [ZIO Test](https://zio.dev/reference/test/) that check the same behaviour automatically.

Remember the idea from the [overview](./index.md): routes are a function from a request to a response. So a test does not need a server, a port or a network connection. It builds a `Request`, hands it to the routes, and checks the `Response` that comes back.

## 1. Add the Test Dependencies

ZIO Test is a separate library, needed only for tests. Add these lines to `build.sbt`:

```scala
// ZIO Test: the test library (test scope)
libraryDependencies += "dev.zio" %% "zio-test"     % "@ZIO_VERSION@" % Test

// ZIO Test sbt integration (test scope)
libraryDependencies += "dev.zio" %% "zio-test-sbt" % "@ZIO_VERSION@" % Test
testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework")
```

The `% Test` suffix keeps both libraries out of the application itself, and the `testFrameworks` line tells sbt how to find and run ZIO tests. Tests live in their own folder, next to `main`: create `src/test/scala/BooksAppSpec.scala`. The code in the next four sections goes into that file, below one `import zio.test._` and the `import zio.http._` and `import zio._` lines it needs.

```scala mdoc:invisible
// The finished app from part 5. On this page, the tests call BooksApp.routes.
// Explicit ZIO imports: in mdoc's shared scope, `import zio._` would make the package `zio.test`
// clash with the `test` method imported by `import zio.test._` below.
import zio.{IO, Ref, Scope, UIO, ULayer, ZIO, ZIOAppDefault, ZLayer}
import zio.http._
import zio.schema.{DeriveSchema, Schema}

final case class Book(id: Int, title: String, author: String, year: Int)
object Book { implicit val schema: Schema[Book] = DeriveSchema.gen[Book] }
final case class NewBook(title: String, author: String, year: Int)
object NewBook { implicit val schema: Schema[NewBook] = DeriveSchema.gen[NewBook] }
final case class ApiError(message: String)
object ApiError { implicit val schema: Schema[ApiError] = DeriveSchema.gen[ApiError] }
final case class BookNotFound(id: Int)

trait BookRepo {
  def all: UIO[List[Book]]
  def get(id: Int): IO[BookNotFound, Book]
  def add(newBook: NewBook): UIO[Book]
}

final case class InMemoryBookRepo(books: Ref[Map[Int, Book]]) extends BookRepo {
  def all: UIO[List[Book]] = books.get.map(_.values.toList.sortBy(_.id))
  def get(id: Int): IO[BookNotFound, Book] =
    books.get.flatMap(current => ZIO.fromOption(current.get(id)).orElseFail(BookNotFound(id)))
  def add(newBook: NewBook): UIO[Book] =
    books.modify { current =>
      val id   = if (current.isEmpty) 1 else current.keys.max + 1
      val book = Book(id, newBook.title, newBook.author, newBook.year)
      (book, current + (id -> book))
    }
}

object InMemoryBookRepo {
  val initialBooks: List[Book] =
    List(
      Book(1, "Dune", "Frank Herbert", 1965),
      Book(2, "Neuromancer", "William Gibson", 1984),
      Book(3, "Count Zero", "William Gibson", 1986),
    )
  val layer: ULayer[BookRepo] =
    ZLayer.fromZIO(Ref.make(initialBooks.map(book => book.id -> book).toMap).map(InMemoryBookRepo(_)))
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

  def run = Server.serve(routes).provide(Server.default, InMemoryBookRepo.layer)
}
```

## 2. Write the First Test

Our first test asks for book `1` and checks both the status and the decoded book. `Routes#runZIO` passes a request to the routes and returns the response as an effect:

```scala mdoc:silent
import zio.test._

val getDune =
  test("GET /books/1 returns Dune") {
    for {
      response <- BooksApp.routes.runZIO(Request.get("/books/1"))
      book     <- response.body.asJson[Book]
    } yield assertTrue(
      response.status == Status.Ok,
      book.title == "Dune",
    )
  }
```

Line by line:

- `import zio.test._` brings in ZIO Test: `test`, `suite`, `assertTrue` and the spec types.
- `test("...") { ... }` defines one test case with a readable name and a body that is a ZIO effect.
- `Request.get("/books/1")` builds the same request that `curl localhost:8080/books/1` sends.
- `BooksApp.routes.runZIO(...)` runs the matching handler and produces its `Response`, with no server involved.
- `response.body.asJson[Book]` decodes the JSON body with the schema of `Book`, exactly as our `POST` handler decodes request bodies.
- `assertTrue(...)` checks every condition; when one is false, ZIO Test reports which one and the values involved.

## 3. Test the Error Responses

Error responses are part of our API's contract, so they deserve tests too. An unknown id must answer `404` with a JSON message:

```scala mdoc:silent
val unknownBook =
  test("GET /books/42 returns 404 Not Found") {
    for {
      response <- BooksApp.routes.runZIO(Request.get("/books/42"))
      error    <- response.body.asJson[ApiError]
    } yield assertTrue(
      response.status == Status.NotFound,
      error.message == "No book with id 42",
    )
  }
```

A request with query parameters needs a `URL` instead of a plain path string. `URL.root / "books"` builds the path, and `URL#addQueryParam` appends `?limit=abc`:

```scala mdoc:silent
val malformedLimit =
  test("GET /books?limit=abc returns 400 Bad Request") {
    val request = Request.get((URL.root / "books").addQueryParam("limit", "abc"))
    for {
      response <- BooksApp.routes.runZIO(request)
    } yield assertTrue(response.status == Status.BadRequest)
  }
```

## 4. Test a Change of State

Finally, let's check that a created book is saved. The test sends a `POST` with a JSON body, built with the same `Body.json` our handlers use, then fetches the new book by its id:

```scala mdoc:silent
val createBook =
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
  }
```

The test expects id `4`, because it starts from the three initial books. The next section makes sure that is always true.

## 5. Collect the Tests in a Spec

A ZIO test file is an object that extends `ZIOSpecDefault` and defines `spec`. We group our tests in a `suite` and provide the services they need:

```scala mdoc:silent
object BooksAppSpec extends ZIOSpecDefault {

  def spec =
    suite("BooksApp")(
      getDune,
      unknownBook,
      createBook,
      malformedLimit,
    ).provide(InMemoryBookRepo.layer, Scope.default)
}
```

Line by line:

- `object BooksAppSpec extends ZIOSpecDefault` makes the object a test file that sbt finds and runs.
- `suite("BooksApp")(...)` groups the four tests under one name.
- `Spec#provide` with `InMemoryBookRepo.layer` gives the tests the `BookRepo` their routes need, exactly as `ZIO#provide` in `run` gives it to the server. `Spec#provide` builds the layer separately for each test, so every test starts with the same three books, and the book created in one test never leaks into another.
- `Scope.default` satisfies the second requirement of `Routes#runZIO`: a `Scope`, in which ZIO HTTP can open resources while it handles the request and close them afterwards. When the server runs our routes, it takes care of the `Scope`; in a test, we provide one ourselves.

:::note
On this page, each test is a `val` so we can show it on its own. In `BooksAppSpec.scala`, you can just as well write the four `test(...)` calls directly inside `suite("BooksApp")(...)`, which is what the companion file below does.
:::

## 6. Run the Tests

Let's run the tests from the project folder:

```bash
sbt test
```

ZIO Test runs the four tests and reports each one (the order of the lines may vary, because tests run in parallel):

```
+ BooksApp
  + GET /books/42 returns 404 Not Found
  + GET /books/1 returns Dune
  + POST /books saves a new book
  + GET /books?limit=abc returns 400 Bad Request
4 tests passed. 0 tests failed. 0 tests ignored.
```

Try breaking the app on purpose to see a failure: change the message in the `GET /books/{id}` handler, run `sbt test` again, and read how ZIO Test points at the condition that failed and the values it compared.

## Putting It Together

Our project now has the finished app from [Part 5](./error-responses.md) in `src/main/scala/BooksApp.scala` and its tests in `src/test/scala/BooksAppSpec.scala`. The companion test file contains the same four tests as the sections above; the only difference is that they sit directly inside the suite instead of in separate `val`s:

```scala mdoc:passthrough
import utils._

printSource("zio-http-example-rest-api-tutorial/src/test/scala/example/restapi/BooksAppSpec.scala")
```

## Running the Examples

All the code from this tutorial is in [`zio-http-example-rest-api-tutorial`](https://github.com/zio/zio-http/tree/main/zio-http-example-rest-api-tutorial). Each part's version of `BooksApp.scala` is in its own package (`example.restapi.part1` to `example.restapi.part4`; the finished app from part 5 is in `example.restapi`). From that folder, start any part with `sbt "runMain example.restapi.part2.BooksApp"` or the finished app with `sbt "runMain example.restapi.BooksApp"`, and run the tests with `sbt test`. Each file also runs on its own with `scala-cli run BooksApp.scala` from its folder.

## What You've Learned

Congratulations, you have built and tested your first REST API with ZIO HTTP! In this tutorial, you learned:

- How a ZIO HTTP server turns a request into a response: a `Routes` value holds route patterns such as `Method.GET / "books" / int("id")`, each paired with a handler, and `Server.serve` runs them
- How to read path parameters with typed segments such as `int("id")`, and query parameters with `Request#queryParam`, `Request#queryOrElse` and `Request#query`
- How to send and receive JSON by deriving a `Schema` with `DeriveSchema.gen` and using `Body.json` and `Body#asJson`
- How to share state between requests with a `BookRepo` service backed by a `Ref` and provided with a `ZLayer`
- How to turn typed failures into clear error responses, and how to test routes directly with `Routes#runZIO`, without starting a server

You now have a solid foundation in ZIO HTTP. The next step is to apply it to the parts of a real service that this tutorial left out, such as middleware, authentication and documentation.

## Where to Go Next

- **Want the books to survive a restart?** Continue with [Part 7: Store the Books in a Database](./store-books-in-a-database.md), which keeps them in an embedded H2 database and runs these same tests against it.
- **Want to know more about routing?** Read the [`Routes`](../../reference/routing/routes.md), [`RoutePattern`](../../reference/routing/route_pattern.md) and [`PathCodec`](../../reference/routing/path_codec.md) reference pages, which cover more path segment types, such as `string` and `uuid`.
- **Want to know more about requests and responses?** The [`Request`](../../reference/request.md), [`Response`](../../reference/response/response.md) and [`Body`](../../reference/body/body.md) reference pages list the other ways to read input and build answers.
- **Ready to test more?** The how-to guide [Testing HTTP Applications](../testing-http-apps.md) shows `TestClient`, `TestServer` and more testing patterns.
- **Want to add logging, CORS or timeouts to every route?** Read about [middleware](../../reference/aop/middleware.md).
- **Want an API description and a typed client for free?** The [declarative `Endpoint` API](../../reference/endpoint.md) describes routes as data, from which ZIO HTTP generates OpenAPI documentation and clients.
