//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file InventoryService.scala
// Run from this folder:  scala-cli run ConnectionPoolExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.clientresilience.ConnectionPoolExample"

package example.clientresilience

import zio._

import zio.http._

/**
 * Call Other Services Reliably — Sizing the Connection Pool
 *
 * The client keeps a pool of connections for each host. With a fixed pool of
 * four connections, twenty parallel requests that each take 200 milliseconds
 * run four at a time, so they take about one second in total once the JVM has
 * warmed up.
 */
object ConnectionPoolExample extends ZIOAppDefault {

  val config: ZClient.Config =
    ZClient.Config.default
      .fixedConnectionPool(4)
      .connectionTimeout(1.second)
      .idleTimeout(10.seconds)

  val program =
    for {
      baseUrl <- InventoryService.start
      client  <- ZIO.service[Client]
      twenty = ZIO.foreachParDiscard(1 to 20) { i =>
        client.batched(Request.get(baseUrl / "prices" / i.toString))
      }
      _       <- twenty // the first run also pays for JVM warm-up and opening connections
      elapsed <- twenty.timed.map(_._1)
      _       <- Console.printLine(s"20 requests took ${elapsed.toMillis} ms")
    } yield ()

  def run =
    program.provide(
      ZLayer.succeed(config),
      Client.fromConfig,
      InventoryService.server,
    )
}
