//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file InventoryService.scala
// Run from this folder:  scala-cli run CompleteExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.clientresilience.CompleteExample"

package example.clientresilience

import java.util.concurrent.TimeoutException

import zio._

import zio.http._

/**
 * Call Other Services Reliably — Putting It Together
 *
 * One client that logs every request, bounds each attempt with a timeout,
 * retries `5xx` responses and timeouts with exponential backoff, gives up after
 * twelve seconds in total, and uses a sized connection pool.
 */
object CompleteExample extends ZIOAppDefault {

  final case class ServerError(status: Status) extends Exception(s"server answered ${status.code}")

  final class InventoryClient(client: Client, baseUrl: URL) {

    private val retryPolicy: Schedule[Any, Any, Any] =
      Schedule.exponential(100.millis).jittered && Schedule.recurs(3)

    private def failOnServerError(response: Response): IO[ServerError, Response] =
      if (response.status.isServerError) ZIO.fail(ServerError(response.status))
      else ZIO.succeed(response)

    def get(path: String): Task[String] = {
      val url = baseUrl.addPath(path)
      client
        .batched(Request.get(url))
        .flatMap(failOnServerError)
        .timeoutFail(new TimeoutException(s"GET $url took longer than 5 seconds"))(5.seconds)
        .tapError(error => ZIO.logWarning(s"GET $url failed: ${error.getMessage}"))
        .retry(retryPolicy)
        .timeoutFail(new TimeoutException(s"GET $url did not succeed within 12 seconds"))(12.seconds)
        .flatMap(_.body.asString)
    }
  }

  object InventoryClient {
    val logRequests =
      ZClientAspect.requestLogging(
        level = (status: Status) => if (status.isError) LogLevel.Warning else LogLevel.Info,
      )

    def make(baseUrl: URL): URIO[Client, InventoryClient] =
      ZIO.serviceWith[Client](client => new InventoryClient(client @@ logRequests, baseUrl))
  }

  val config: ZClient.Config =
    ZClient.Config.default
      .fixedConnectionPool(8)
      .connectionTimeout(1.second)
      .idleTimeout(10.seconds)

  val program =
    for {
      baseUrl   <- InventoryService.start
      inventory <- InventoryClient.make(baseUrl)
      stock     <- inventory.get("/stock/42")
      _         <- Console.printLine(stock)
      slow      <- inventory.get("/slow").either
      _         <- Console.printLine(slow)
    } yield ()

  def run =
    program.provide(
      ZLayer.succeed(config),
      Client.fromConfig,
      InventoryService.server,
    )
}
