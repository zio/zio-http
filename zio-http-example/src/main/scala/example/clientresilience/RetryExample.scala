//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file InventoryService.scala
// Run from this folder:  scala-cli run RetryExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.clientresilience.RetryExample"

package example.clientresilience

import java.util.concurrent.TimeoutException

import zio._

import zio.http._

/**
 * Call Other Services Reliably — Retrying Transient Failures with a Schedule
 *
 * A `5xx` response is a successful call as far as the client is concerned, so
 * we turn it into a failure first. Then `ZIO#retry` sends the request again,
 * following an exponential backoff schedule. The timeout sits inside the retry,
 * so it bounds each attempt.
 */
object RetryExample extends ZIOAppDefault {

  final case class ServerError(status: Status) extends Exception(s"server answered ${status.code}")

  def failOnServerError(response: Response): IO[ServerError, Response] =
    if (response.status.isServerError) ZIO.fail(ServerError(response.status))
    else ZIO.succeed(response)

  val retryPolicy: Schedule[Any, Any, Any] =
    Schedule.exponential(100.millis).jittered && Schedule.recurs(3)

  val retryingClient: URIO[Client, Client] =
    ZIO.serviceWith[Client](_.retry(retryPolicy))

  val transientOnly: Schedule[Any, Throwable, Any] =
    retryPolicy && Schedule.recurWhile[Throwable] {
      case _: ServerError | _: TimeoutException => true
      case _                                    => false
    }

  val logRequests =
    ZClientAspect.requestLogging(
      level = (status: Status) => if (status.isError) LogLevel.Warning else LogLevel.Info,
    )

  def get(client: Client, url: URL): Task[Response] =
    client
      .batched(Request.get(url))
      .flatMap(failOnServerError)
      .timeoutFail(new TimeoutException(s"GET $url took longer than 5 seconds"))(5.seconds)
      .tapError(error => ZIO.logWarning(s"GET $url failed: ${error.getMessage}"))
      .retry(retryPolicy)

  val program =
    for {
      baseUrl  <- InventoryService.start
      client   <- ZIO.serviceWith[Client](_ @@ logRequests)
      response <- get(client, baseUrl / "stock" / "42")
      body     <- response.body.asString
      _        <- Console.printLine(body)
    } yield ()

  def run = program.provide(Client.default, InventoryService.server)
}
