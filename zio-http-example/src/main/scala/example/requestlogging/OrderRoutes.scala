package example.requestlogging

import zio._

import zio.http._

/**
 * Log HTTP Requests — The Routes to Log
 *
 * A small orders API shared by the examples of this guide. The order lookup
 * logs a line of its own, so the examples can show which annotations reach the
 * handler's log lines. It has no `main`.
 */
object OrderRoutes {
  val routes: Routes[Any, Response] =
    Routes(
      Method.GET / "orders"                  -> handler(Response.text("order-1, order-2")),
      Method.GET / "orders" / int("orderId") -> handler { (orderId: Int, _: Request) =>
        ZIO.logInfo(s"Looking up order $orderId").as {
          if (orderId == 1) Response.text("order-1") else Response.notFound
        }
      },
    )
}
