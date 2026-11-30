//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-http-metrics:3.12.0"
//> using file OrderRoutes.scala
// Run from this folder:  scala-cli run Step7SeparateMiddlewareExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.prometheusmetrics.Step7SeparateMiddlewareExample"

package example.prometheusmetrics

import zio._

import zio.http._
import zio.http.metrics.MetricsEndpoint

/**
 * Expose Prometheus Metrics — Instrumenting Only Some Routes
 *
 * Records metrics for the orders API but not for the `/health` probe, and
 * serves the metrics with `MetricsEndpoint.endpointRoute`.
 */
object Step7SeparateMiddlewareExample extends ZIOAppDefault {
  val health: Routes[Any, Response] =
    Routes(Method.GET / "health" -> handler(Response.ok))

  val app =
    (OrderRoutes.routes @@ Middleware.metrics()) ++ health ++ MetricsEndpoint.endpointRoute()

  val run =
    Server
      .serve(app)
      .provide(Server.default, MetricsEndpoint.layers())
}
