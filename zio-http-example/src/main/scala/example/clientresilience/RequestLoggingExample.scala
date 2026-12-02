//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file InventoryService.scala
// Run from this folder:  scala-cli run RequestLoggingExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.clientresilience.RequestLoggingExample"

package example.clientresilience

import zio._

import zio.http._

/**
 * Call Other Services Reliably — Logging Each Request
 *
 * `ZClientAspect.requestLogging` logs one line per request with its method,
 * URL, status code and duration. Error statuses are logged at the warning
 * level.
 */
object RequestLoggingExample extends ZIOAppDefault {

  val logRequests =
    ZClientAspect.requestLogging(
      level = (status: Status) => if (status.isError) LogLevel.Warning else LogLevel.Info,
    )

  val program =
    for {
      baseUrl <- InventoryService.start
      client  <- ZIO.serviceWith[Client](_ @@ logRequests)
      _       <- client.batched(Request.get(baseUrl / "stock" / "42"))
      _       <- client.batched(Request.get(baseUrl / "prices" / "42"))
    } yield ()

  def run = program.provide(Client.default, InventoryService.server)
}
