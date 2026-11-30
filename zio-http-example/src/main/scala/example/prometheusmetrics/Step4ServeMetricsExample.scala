//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-http-metrics:3.12.0"
//> using file OrderRoutes.scala
// Run from this folder:  scala-cli run Step4ServeMetricsExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.prometheusmetrics.Step4ServeMetricsExample"

package example.prometheusmetrics

import zio._

import zio.http._
import zio.http.metrics.MetricsEndpoint

/**
 * Expose Prometheus Metrics — Instrumenting Routes and Serving `/metrics`
 *
 * Serves the orders API on port 8080, records HTTP metrics for every route, and
 * serves them in the Prometheus text format at `GET /metrics`.
 */
object Step4ServeMetricsExample extends ZIOAppDefault {
  val run =
    Server
      .serve(MetricsEndpoint.withMetrics(OrderRoutes.routes))
      .provide(Server.default, MetricsEndpoint.layers())
}
