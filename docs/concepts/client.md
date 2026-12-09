---
title: "Client Concepts"
sidebar_label: "Client"
description: "How the ZIO HTTP client works as a function from Request to Response, including connection pooling, streaming and middleware."
---

# Client

The ZIO HTTP Client allows your application to make outbound HTTP requests to external services. Built on ZIO and Netty, it provides a purely functional, type-safe API for HTTP communication with support for connection pooling, streaming, and middleware.

## Client as a Function

At its core, the client can be thought of as a function from `Request` to `Response`:

```
Request => ZIO[R, Throwable, Response]
```

You construct a request, send it through the client, and receive a response wrapped in a ZIO effect. The effect captures potential failures (network errors, timeouts, malformed responses) in a type-safe manner.

```scala mdoc:compile-only
import zio._
import zio.http._

val program =
  for {
    response <- Client.batched(Request.get("https://api.example.com/users"))
    body     <- response.body.asString
  } yield body
```

The `Client` service comes from the environment, so the program is run with the `Client.default` layer, for example `program.provide(Client.default)`.

## Batched vs Streaming

The client supports two execution modes:

**Batched mode** buffers the entire response body in memory. Connection lifecycle is managed automatically. Use this for typical API calls where response sizes are reasonable.

**Streaming mode** allows processing large response bodies without loading them entirely into memory. `Client.streaming` needs a `Scope`, which keeps the connection open while the body is read; `Client.streamingWith` turns the response into a `ZStream` and releases the connection when the stream ends. Use this for large file downloads or responses of unknown size.

```scala mdoc:compile-only
import zio._
import zio.http._
import zio.stream._

// Batched - automatic resource management
val batched = Client.batched(Request.get("https://api.example.com/data"))

// Streaming - the body is read chunk by chunk, never as a whole
val streaming =
  Client
    .streamingWith(Request.get("https://example.com/large-file"))(_.body.asStream)
    .runCount
```

## Connection Pooling

The client maintains a pool of connections to hosts, reusing them across requests. This avoids the overhead of establishing new TCP connections for every request. The connection pool is configured automatically but can be tuned:

- Pool size for each scheme, host and port (the default is a fixed pool of 10 connections)
- A dynamic pool with a minimum, a maximum and a time-to-live for unused connections
- The idle timeout of a connection (50 seconds by default)

## SSL/TLS Support

The client supports secure connections out of the box. For most cases, the default SSL configuration works. Custom SSL configurations are available for scenarios like self-signed certificates or client certificate authentication.

## Middleware

Client middleware lets you intercept requests and responses for cross-cutting concerns. A client middleware is a `ZClientAspect`, applied with `client @@ aspect`. The built-in ones cover:

- Logging requests and responses (`ZClientAspect.debug`, `ZClientAspect.requestLogging`, `ZClientAspect.curlLogger`)
- Following redirects (`ZClientAspect.followRedirects`)
- Forwarding headers from the incoming request (`ZClientAspect.forwardHeaders`)

For other concerns, such as metrics, you write your own aspect. Retrying is not an aspect: `ZClient#retry` returns a client that retries failed requests. Middleware composes, so you can layer multiple concerns without tangling your business logic.

For detailed configuration and examples, see the [Client Reference](./../reference/client.md).
