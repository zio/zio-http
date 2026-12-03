# Build Your First REST API — companion project

Runnable code for the tutorial [Build Your First REST API with ZIO HTTP](../docs/guides/build-your-first-rest-api/index.md).

Each part of the tutorial grows the same `BooksApp.scala`. The state of the file at the end of each part is in its own package:

| Tutorial part                  | File                                                     |
|--------------------------------|----------------------------------------------------------|
| 1. Your First Route            | `src/main/scala/example/restapi/part1/BooksApp.scala`    |
| 2. Path and Query Parameters   | `src/main/scala/example/restapi/part2/BooksApp.scala`    |
| 3. JSON Bodies                 | `src/main/scala/example/restapi/part3/BooksApp.scala`    |
| 4. A Books Service             | `src/main/scala/example/restapi/part4/BooksApp.scala`    |
| 5. Error Responses (final app) | `src/main/scala/example/restapi/BooksApp.scala`          |
| 6. Your First Test             | `src/test/scala/example/restapi/BooksAppSpec.scala`      |
| 7. Store the Books in a Database | `src/main/scala/example/restapi/part7/BooksApp.scala` and `src/test/scala/example/restapi/part7/BooksAppSpec.scala` |

Run a part (the server listens on port 8080; stop it with Ctrl+C):

```bash
sbt "runMain example.restapi.part1.BooksApp"
sbt "runMain example.restapi.BooksApp"
sbt "runMain example.restapi.part7.BooksApp"
```

Part 7 stores the books in the file `books.mv.db` in this folder; delete the file to start again from the three initial books.

Run the tests:

```bash
sbt test
```
