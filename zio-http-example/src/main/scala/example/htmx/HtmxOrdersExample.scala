//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-http-htmx:3.12.0"
// Run from this folder:  scala-cli run HtmxOrdersExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.htmx.HtmxOrdersExample"

package example.htmx

import zio._

import zio.http._
import zio.http.htmx._
import zio.http.template._

/**
 * Build HTMX Pages — Putting It Together
 *
 * Serves an HTML page at `GET /` with a button that loads the order list from
 * `GET /orders` and swaps it into the page, without a full page reload.
 */
object HtmxOrdersExample extends ZIOAppDefault {

  val page: Html =
    html(
      head(
        title("Orders"),
        script(srcAttr := "https://unpkg.com/htmx.org@2.0.4"),
      ),
      body(
        h1("Orders"),
        button(
          hxGetAttr    := "/orders",
          hxTargetAttr := "#orders",
          hxSwapAttr   := "innerHTML",
          "Load orders",
        ),
        div(idAttr     := "orders", "No orders loaded yet."),
      ),
    )

  def orderList(orders: List[String]): Html =
    ul(orders.map(order => li(order)))

  val routes: Routes[Any, Response] =
    Routes(
      Method.GET / ""       -> handler(Response.html(page)),
      Method.GET / "orders" -> handler(Response.html(orderList(List("order-1", "order-2")))),
    )

  val run = Server.serve(routes).provide(Server.default)
}
