package example.prometheusmetrics

import zio.http._

/**
 * Expose Prometheus Metrics — The Routes to Instrument
 *
 * A small orders API shared by the examples of this guide. It has no `main`.
 */
object OrderRoutes {
  val routes: Routes[Any, Response] =
    Routes(
      Method.GET / "orders"                  -> handler(Response.text("order-1, order-2")),
      Method.GET / "orders" / int("orderId") -> handler { (orderId: Int, _: Request) =>
        if (orderId == 1) Response.text("order-1") else Response.notFound
      },
    )
}
