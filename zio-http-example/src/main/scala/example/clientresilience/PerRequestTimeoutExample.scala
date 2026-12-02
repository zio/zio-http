//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file InventoryService.scala
// Run from this folder:  scala-cli run PerRequestTimeoutExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.clientresilience.PerRequestTimeoutExample"

package example.clientresilience

import java.util.concurrent.TimeoutException

import zio._

import zio.http._

/**
 * Call Other Services Reliably — Bounding Each Request with a Timeout
 *
 * `ZIO#timeoutFail` interrupts a request that takes longer than the given
 * duration and fails with the given error instead.
 */
object PerRequestTimeoutExample extends ZIOAppDefault {

  def get(client: Client, url: URL): Task[Response] =
    client
      .batched(Request.get(url))
      .timeoutFail(new TimeoutException(s"GET $url took longer than 2 seconds"))(2.seconds)

  val program =
    for {
      baseUrl <- InventoryService.start
      client  <- ZIO.service[Client]
      result  <- get(client, baseUrl / "slow").either
      _       <- Console.printLine(result)
    } yield ()

  def run = program.provide(Client.default, InventoryService.server)
}
