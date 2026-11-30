//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-http-metrics:3.12.0"
//> using file OrderRoutes.scala
// Run from this folder:  scala-cli run Step6CustomizedMetricsExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.prometheusmetrics.Step6CustomizedMetricsExample"

package example.prometheusmetrics

import zio._
import zio.metrics.MetricLabel

import zio.http._
import zio.http.metrics.MetricsEndpoint

/**
 * Expose Prometheus Metrics — Changing the Path, Labels, and Polling Interval
 *
 * Serves the metrics at `GET /prometheus`, tags every HTTP metric with a
 * `service="orders"` label, and refreshes the published snapshot every 5
 * seconds.
 */
object Step6CustomizedMetricsExample extends ZIOAppDefault {
  val app =
    MetricsEndpoint.withMetrics(
      OrderRoutes.routes,
      metricsPath = "prometheus",
      extraLabels = Set(MetricLabel("service", "orders")),
    )

  val run =
    Server
      .serve(app)
      .provide(Server.default, MetricsEndpoint.layers(pollingInterval = 5.seconds))
}
