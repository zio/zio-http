---
id: call-other-services-reliably
title: "How to Call Other Services Reliably with the Client"
sidebar_label: "Call Other Services Reliably"
description: "Log each client request, bound it with a timeout, retry transient failures with a Schedule, and size the connection pool."
keywords:
  - "HTTP Client"
  - "Retries"
  - "Timeouts"
  - "Connection Pool"
  - "ZClientAspect.requestLogging"
  - "Schedule"
---

In this guide, we take a ZIO HTTP `Client` that calls another service and make it hold up when that service misbehaves. By the end, you will have one client that logs every request, gives up on a request that takes too long, sends a request again when the service answers with a `5xx` status or does not answer in time, and keeps a sized pool of connections to the service.

We build the client one concern at a time: logging first, so we can watch the later steps work, then a timeout, then retries, then the connection pool. The last section puts all four into one small client class.

## The Problem

A service that calls another service over HTTP inherits that service's bad moments. A deploy restarts it and it answers `503 Service Unavailable` for a few seconds; a slow database query keeps a request open for half a minute; a burst of traffic opens hundreds of connections at once. If the calling code sends each request once, with no time limit, one slow call holds a fiber and a connection until the remote side gives up, and one `503` becomes an error for your own user even though the next attempt a moment later would have worked.

Handling this by hand means a loop around every call. With the JDK's own HTTP client, a call with a timeout and three retries looks like this:

```scala mdoc:compile-only
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

val http = HttpClient.newHttpClient()

def getStock(sku: String): String = {
  val request =
    HttpRequest
      .newBuilder(URI.create(s"http://inventory.internal/stock/$sku"))
      .timeout(Duration.ofSeconds(5))
      .build()

  var attempt              = 0
  var delayMillis          = 100L
  var result: String       = null
  var lastError: Throwable = null
  while (result == null && attempt < 4) {
    attempt += 1
    try {
      val response = http.send(request, HttpResponse.BodyHandlers.ofString())
      if (response.statusCode() >= 500) lastError = new RuntimeException(s"server answered ${response.statusCode()}")
      else result = response.body()
    } catch {
      case e: java.io.IOException => lastError = e
    }
    if (result == null && attempt < 4) {
      Thread.sleep(delayMillis)
      delayMillis *= 2
    }
  }
  if (result == null) throw lastError
  result
}
```

The retry policy, the backoff, the status check and the logging (still missing here) are tangled with the call itself, so every other call to every other service copies the loop, and the copies drift: one retries `404`, another forgets the backoff, a third blocks a thread in `Thread.sleep`.

With ZIO HTTP, each concern is a separate value: a client aspect for logging, `ZIO#timeoutFail` for the timeout, a `Schedule` for the retry policy and a `ZClient.Config` for the pool. The request code stays one line.

## Prerequisites

Everything in this guide is in the core module:

```scala
libraryDependencies += "dev.zio" %% "zio-http" % "@VERSION@"
```

The snippets use these imports:

```scala mdoc:silent
import java.util.concurrent.TimeoutException

import zio._
import zio.http._
```

This guide assumes you can send a request with `Client#batched` and provide `Client.default`. If not, start with the [Client](../reference/client.md) reference page.

## The Service We Call

The runnable examples call a small inventory service that runs in the same program, on any open port, so they work without network access. It has three endpoints, each standing in for one kind of bad moment:

- `GET /stock/<sku>` answers `503 Service Unavailable` to the first two requests it receives, then `200 OK` with a stock count, like a service that is restarting.
- `GET /slow` waits thirty seconds before it answers, like a service stuck on a slow query.
- `GET /prices/<sku>` waits 200 milliseconds before it answers, like a healthy service under load.

`InventoryService.start` installs these routes on the `Server` in the environment and returns the service's base URL, such as `http://localhost:38291`. The snippets below take that URL as `baseUrl`. You can read the service in `InventoryService.scala`, which each runnable block below includes.

## Logging Each Request with `ZClientAspect.requestLogging`

Before we change how the client behaves, we make it tell us what it does. `ZClientAspect.requestLogging` is a client aspect: a value that we attach to a client with `@@`, and that wraps every request the client sends. It writes one log line per request with the method, URL, status code and duration:

```scala mdoc:silent
val logRequests =
  ZClientAspect.requestLogging(
    level = (status: Status) => if (status.isError) LogLevel.Warning else LogLevel.Info,
  )
```

The `level` function picks the log level from the response status. By default every response is logged at `Info`; here, `4xx` and `5xx` responses are logged at `Warning`, so they stand out. A request that fails without a response, for example because the connection is refused, is logged at the `failureLevel` parameter's level, `Warning` by default, with the message `Http client request failed` and the cause.

We attach the aspect to the client from the environment and send requests as usual:

```scala mdoc:compile-only
def program(baseUrl: URL): ZIO[Client, Throwable, Unit] =
  for {
    client <- ZIO.serviceWith[Client](_ @@ logRequests)
    _      <- client.batched(Request.get(baseUrl / "stock" / "42"))
    _      <- client.batched(Request.get(baseUrl / "prices" / "42"))
  } yield ()
```

With ZIO's default logger, each request becomes one line, with the details as annotations (trimmed here to the interesting ones):

```
level=WARN message="Http client request" method=GET duration_ms=3023 url=http://localhost:34289/stock/42 status_code=503 ...
level=INFO message="Http client request" method=GET duration_ms=286 url=http://localhost:34289/prices/42 status_code=200 ...
```

The first request in a fresh JVM is slow because it also pays for warm-up and for opening the connection; later requests take milliseconds.

The first call to `/stock/42` gets the service's first `503`. The client returned it as a normal response, and the code carried on: a `5xx` status is not an error to the client. We come back to that when we add retries.

`requestLogging` has more parameters: `loggedRequestHeaders` and `loggedResponseHeaders` add the named headers to the line, and `logRequestBody` and `logResponseBody` add the bodies, when they are already in memory. Every parameter has a default, so you name only the ones you change.

<details>
  <summary>Runnable version, with the inventory service from <code>InventoryService.scala</code>: <code>RequestLoggingExample.scala</code></summary>

```scala mdoc:passthrough
import utils._

printSource("zio-http-example/src/main/scala/example/clientresilience/InventoryService.scala")
printSource("zio-http-example/src/main/scala/example/clientresilience/RequestLoggingExample.scala")
```

</details>

## Bounding Each Request with a Timeout

A request to `/slow` keeps a fiber waiting for thirty seconds. To give up sooner, we put a time limit on the effect that sends the request. `ZIO#timeoutFail` runs an effect and, if it has not finished after the given duration, interrupts it and fails with the error we pass:

```scala mdoc:silent
def get(client: Client, url: URL): Task[Response] =
  client
    .batched(Request.get(url))
    .timeoutFail(new TimeoutException(s"GET $url took longer than 2 seconds"))(2.seconds)
```

Calling `get(client, baseUrl / "slow")` now fails after two seconds:

```
Left(java.util.concurrent.TimeoutException: GET http://localhost:44625/slow took longer than 2 seconds)
```

Interrupting the request does not leave a half-used connection in the pool: the client removes the connection of an interrupted request from the pool instead of returning it, so no later request reuses it.

We use `timeoutFail` rather than `ZIO#timeout`, which succeeds with `None` when time runs out. A failure keeps the timeout in the error channel, which is where the retry in the next section looks.

Because the limit is on the effect, each call site can choose its own. That is the difference from the timeouts in `ZClient.Config`, which apply to every request of the client and measure one stage of the connection each:

- `connectionTimeout` limits how long opening a connection may take. The default config has none.
- `idleTimeout` fails a request when its connection receives no data for that long. The default is 50 seconds.
- `bodyReadTimeout` fails a request when, after the headers arrive, no new part of the body arrives for that long. When it is not set, `idleTimeout` applies instead.

None of the three limits the whole request: a service that sends one byte every 40 seconds never trips the default `idleTimeout`. Set them as a floor for every request, and use `timeoutFail` for the time a caller is willing to wait. The connection pool section shows how to provide a client with a custom config.

:::note
`requestLogging` writes its line when a request completes or fails. A request that a timeout interrupts does neither, so it leaves no line. The next section logs timed-out attempts with `ZIO#tapError`.
:::

<details>
  <summary>Runnable version, which starts the inventory service and prints the result of the timed-out call: <code>PerRequestTimeoutExample.scala</code></summary>

```scala mdoc:passthrough
import utils._

printSource("zio-http-example/src/main/scala/example/clientresilience/PerRequestTimeoutExample.scala")
```

</details>

## Retrying Transient Failures with a Schedule

A `503` from a restarting service, or a request that timed out, often succeeds when we send it again a moment later. ZIO describes "again, and when" with a `Schedule`. This one waits 100 milliseconds before the first retry and doubles the wait each time, with random jitter so that many clients do not retry in lockstep, and allows at most three retries, so four attempts in total:

```scala mdoc:silent
val retryPolicy: Schedule[Any, Any, Any] =
  Schedule.exponential(100.millis).jittered && Schedule.recurs(3)
```

`&&` combines two schedules into one that continues while both continue and waits for the longer of their two delays.

A retry only happens on a failure, and a `503` response is a success to the client. So we first turn server errors into failures:

```scala mdoc:silent
final case class ServerError(status: Status) extends Exception(s"server answered ${status.code}")

def failOnServerError(response: Response): IO[ServerError, Response] =
  if (response.status.isServerError) ZIO.fail(ServerError(response.status))
  else ZIO.succeed(response)
```

`Status#isServerError` is true for codes 500 to 599. We leave `4xx` responses alone: a `404` or a `400` means the request itself is wrong, and sending it again gets the same answer.

Now we can retry the whole call with `ZIO#retry`:

```scala mdoc:compile-only
def get(client: Client, url: URL): Task[Response] =
  client
    .batched(Request.get(url))
    .flatMap(failOnServerError)
    .timeoutFail(new TimeoutException(s"GET $url took longer than 5 seconds"))(5.seconds)
    .tapError(error => ZIO.logWarning(s"GET $url failed: ${error.getMessage}"))
    .retry(retryPolicy)
```

The order of the operators decides what each one covers:

- `timeoutFail` comes before `retry`, so it limits each attempt, not all of them together.
- `tapError` logs every failed attempt, including the timed-out ones that `requestLogging` does not see.
- `retry` runs everything before it again: the request, the status check and the timeout.

With the logging aspect attached, calling `get(client, baseUrl / "stock" / "42")` shows two `503` attempts and then the success:

```
level=WARN message="Http client request" method=GET duration_ms=2149 url=http://localhost:39213/stock/42 status_code=503 ...
level=WARN message="GET http://localhost:39213/stock/42 failed: server answered 503"
level=WARN message="Http client request" method=GET duration_ms=23 url=http://localhost:39213/stock/42 status_code=503 ...
level=WARN message="GET http://localhost:39213/stock/42 failed: server answered 503"
level=INFO message="Http client request" method=GET duration_ms=79 url=http://localhost:39213/stock/42 status_code=200 ...
42 units of 42 in stock
```

When all four attempts fail, `retry` fails with the error of the last attempt.

:::warning
Retry only requests that are safe to send twice. A `GET`, `PUT` or `DELETE` should have the same effect however many times it arrives, but a `POST` that creates an order can create it twice if the first attempt reached the service and only the response was lost. Retry a `POST` only when the service deduplicates it, for example with an idempotency key header.
:::

The client also has a `retry` method of its own. `Client#retry` returns a client that sends a request again when sending it fails, such as when the connection is refused or drops:

```scala mdoc:compile-only
val retryingClient: URIO[Client, Client] =
  ZIO.serviceWith[Client](_.retry(retryPolicy))
```

`Client#retry` sees only failures of the transport, below status codes and timeouts: it never retries a `503`, because the client received a response, and a `ZClient#mapZIO` that fails on a `503` does not change that, because `retry` wraps the sending of the request, not the decoding of the response. Use it when connection failures are all you want to retry; use `ZIO#retry` as above when you also want to retry on status codes and timeouts.

To retry only some failures, combine the policy with a schedule that inspects each error. `Schedule.recurWhile` continues while its predicate holds for the error:

```scala mdoc:compile-only
val transientOnly: Schedule[Any, Throwable, Any] =
  retryPolicy && Schedule.recurWhile[Throwable] {
    case _: ServerError | _: TimeoutException => true
    case _                                    => false
  }
```

<details>
  <summary>Runnable version, which sends the retried request to the service and prints the body: <code>RetryExample.scala</code></summary>

```scala mdoc:passthrough
import utils._

printSource("zio-http-example/src/main/scala/example/clientresilience/RetryExample.scala")
```

</details>

## Sizing the Connection Pool

Opening a TCP connection, and a TLS session on top of it, costs more than sending a request over one that is already open. So the client keeps a pool of open connections for each location, that is, each combination of scheme, host and port, and reuses them. The default config, `ZClient.Config.default`, has a fixed pool of 10 connections per location. When every connection to a location is busy, a new request to it waits until one is released.

To choose the pool size, and the client-wide timeouts from the timeout section, we build a `ZClient.Config` and provide it with `Client.fromConfig` instead of `Client.default`:

```scala mdoc:silent
val config: ZClient.Config =
  ZClient.Config.default
    .fixedConnectionPool(4)
    .connectionTimeout(1.second)
    .idleTimeout(10.seconds)
```

```scala mdoc:compile-only
def program(baseUrl: URL): ZIO[Client, Throwable, Unit] =
  for {
    client <- ZIO.service[Client]
    _      <- ZIO.foreachParDiscard(1 to 20) { i =>
      client.batched(Request.get(baseUrl / "prices" / i.toString))
    }
  } yield ()

def run(baseUrl: URL): Task[Unit] =
  program(baseUrl).provide(
    ZLayer.succeed(config),
    Client.fromConfig,
  )
```

The twenty requests run in parallel, but only four connections exist, so they go out four at a time. Each `/prices` request takes 200 milliseconds, and the runnable example measures the batch once the JVM has warmed up:

```
20 requests took 1122 ms
```

That is five rounds of 200 milliseconds, one for each group of four requests.

`ZClient.Config` has three methods for the pool:

- `fixedConnectionPool(size)` keeps `size` connections per location.
- `dynamicConnectionPool(minimum, maximum, ttl)` keeps between `minimum` and `maximum` connections per location, and closes connections above `minimum` after they stay unused for `ttl`. Use it when traffic to a service comes in bursts.
- `disabledConnectionPool` opens a new connection for every request.

The pool is the client's concurrency limit for each service it calls. Size it to what the remote service can take: a large pool lets a burst of requests through all at once, and a small one makes requests queue in your service instead. The [connection pooling](../reference/client.md#connection-pooling) section of the client reference lists the per-host variants of these configurations.

<details>
  <summary>Runnable version, which times the twenty requests after a warm-up run: <code>ConnectionPoolExample.scala</code></summary>

```scala mdoc:passthrough
import utils._

printSource("zio-http-example/src/main/scala/example/clientresilience/ConnectionPoolExample.scala")
```

</details>

## Putting It Together

The complete example wraps the four pieces in an `InventoryClient` class, so the rest of a program calls `inventory.get("/stock/42")` and gets the logging, the timeouts, the retries and the pool without repeating them. It differs from the sections in four ways: `get` takes a path and builds the URL from the service's base URL, an outer `timeoutFail` gives up after twelve seconds in total however many attempts are left, the class reads the response body so `get` returns a `String`, and the pool has eight connections.

```scala mdoc:passthrough
import utils._

printSource("zio-http-example/src/main/scala/example/clientresilience/CompleteExample.scala")
```

The call to `/stock/42` succeeds on the third attempt, as in the retry section. The call to `/slow` times out twice, after five seconds each, and the outer timeout ends the third attempt at twelve seconds:

```
42 units of 42 in stock
level=WARN message="GET http://localhost:46585/slow failed: GET http://localhost:46585/slow took longer than 5 seconds"
level=WARN message="GET http://localhost:46585/slow failed: GET http://localhost:46585/slow took longer than 5 seconds"
Left(java.util.concurrent.TimeoutException: GET http://localhost:46585/slow did not succeed within 12 seconds)
```

## Running the Examples

All runnable code from this guide is in [`zio-http-example/src/main/scala/example/clientresilience/`](https://github.com/zio/zio-http/tree/main/zio-http-example/src/main/scala/example/clientresilience). Run any file from that folder with `scala-cli run <File>.scala`, or from the repository root with `sbt "zioHttpExample/runMain example.clientresilience.<ObjectName>"`. Each example starts the inventory service on an open port and calls it, so nothing else needs to be running.

## Going Further

- The [Client](../reference/client.md) reference covers the other client aspects, such as [`ZClientAspect.debug`](../reference/client.md#debugging-aspects) and [`ZClientAspect.followRedirects`](../reference/client.md#follow-redirects), and the rest of [`ZClient.Config`](../reference/client.md#configuring-zio-http-client), including SSL and proxies.
- [How to Log HTTP Requests and Add Log Annotations](./log-http-requests.md) does for a server what the logging section does for a client: one log line per request, with `Middleware.requestLogging`.
- ZIO's [Schedule](https://zio.dev/reference/schedule/) documentation lists the other schedules and combinators, such as `Schedule.spaced` for a fixed delay and `Schedule.upTo` for a time budget.
- To check how your service reacts when a dependency misbehaves, test it against a fake service as in [How to Test HTTP Applications](./testing-http-apps.md).
