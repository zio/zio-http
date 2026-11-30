//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file Model.scala
// Run from this folder:  scala-cli run Step4RoutesHandleErrorExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.domainerrors.Step4RoutesHandleErrorExample"

package example.domainerrors

import zio._

import zio.http._

/**
 * Map Domain Errors to HTTP Responses — Map Errors on Routes with handleError
 *
 * Handlers fail with the domain error type `BookError`, and one `handleError`
 * call on the routes turns each error case into a status code and a body.
 */
object Step4RoutesHandleErrorExample extends ZIOAppDefault {

  val routes: Routes[Any, BookError] =
    Routes(
      Method.GET / "books" / int("id")             -> handler { (id: Int, _: Request) =>
        BookRepo.find(id).map(book => Response.text(book.title))
      },
      Method.POST / "books" / int("id") / "borrow" -> handler { (id: Int, _: Request) =>
        BookRepo.borrow(id).map(book => Response.text(s"You borrowed ${book.title}"))
      },
    )

  val app: Routes[Any, Response] =
    routes.handleError {
      case BookNotFound(id) => Response.notFound(s"Book $id does not exist")
      case BookOnLoan(id)   => Response.error(Status.Conflict, s"Book $id is on loan")
    }

  def run = Server.serve(app).provide(Server.default)
}
