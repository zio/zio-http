//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"

package example.clientresilience

import zio._

import zio.http._

/**
 * The service the client examples call. It runs in the same program, on any
 * open port, so each example works without network access:
 *
 *   - `GET /stock/<sku>` answers `503 Service Unavailable` to the first two
 *     requests it receives, then `200 OK`.
 *   - `GET /slow` waits thirty seconds before it answers.
 *   - `GET /prices/<sku>` waits 200 milliseconds before it answers.
 */
object InventoryService {

  def routes(unavailableLeft: Ref[Int]): Routes[Any, Response] =
    Routes(
      Method.GET / "stock" / string("sku")  -> handler { (sku: String, _: Request) =>
        unavailableLeft.getAndUpdate(n => (n - 1).max(0)).map { left =>
          if (left > 0) Response.status(Status.ServiceUnavailable)
          else Response.text(s"42 units of $sku in stock")
        }
      },
      Method.GET / "slow"                   -> handler {
        ZIO.sleep(30.seconds).as(Response.text("finally"))
      },
      Method.GET / "prices" / string("sku") -> handler { (sku: String, _: Request) =>
        ZIO.sleep(200.millis).as(Response.text(s"$sku costs 9.99"))
      },
    )

  /**
   * Starts the service on the `Server` in the environment and returns its base
   * URL, such as `http://localhost:38291`.
   */
  val start: ZIO[Server, Nothing, URL] =
    for {
      unavailableLeft <- Ref.make(2)
      port            <- Server.install(routes(unavailableLeft))
      url             <- ZIO.fromEither(URL.decode(s"http://localhost:$port")).orDie
    } yield url

  /** A server layer that listens on any open port. */
  val server: ZLayer[Any, Throwable, Server] =
    Server.defaultWith(_.onAnyOpenPort)
}
