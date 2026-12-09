---
id: index
title: "Introduction to ZIO HTTP"
sidebar_label: "Introduction"
slug: /introduction
---

ZIO HTTP is a Scala library for building scalable, correct, and efficient HTTP clients and servers. Powered by ZIO and [Netty](https://netty.io/), it lets you write highly scalable and performant web applications in idiomatic Scala.

ZIO HTTP is designed in terms of **HTTP as function**, where both server and client are a function from a request to a response, with a focus on type safety, composability, and testability.

@PROJECT_BADGES@

Some of the key features of ZIO HTTP are:

**ZIO Native**: ZIO HTTP is built atop ZIO, a type-safe, composable, and asynchronous effect system for Scala. It inherits all the benefits of ZIO, including testability, composability, and type safety.

**Cloud-Native**: ZIO HTTP is designed for cloud-native environments and supports building highly scalable and performant web applications. Built atop ZIO, it features built-in support for concurrency, parallelism, resource management, error handling, structured logging, configuration management, and metrics instrumentation.

**Imperative and Declarative Endpoints**: ZIO HTTP provides a declarative API for defining HTTP endpoints besides the imperative API. With imperative endpoints, both the shape of the endpoint and the logic are defined together, while with declarative endpoints, the description of the endpoint is separated from its logic. Developers can choose the style that best fits their needs. The tutorial [From Routes to Declarative Endpoints](guides/from-routes-to-declarative-endpoints.md) walks from one style to the other, and on to OpenAPI, Swagger UI and a typed client.

**Type-Driven API Design**: Besides declarative endpoint descriptions, ZIO HTTP provides a type-driven API design that leverages Scala's type system to ensure correctness and safety at compile time. So the implementation of the endpoint is type-checked against the description of the endpoint.

**Middleware Support**: ZIO HTTP offers [middleware](reference/aop/middleware.md) for incorporating cross-cutting concerns such as logging, metrics, CORS, authentication, and more into your services. The authentication guides start with [Basic Authentication](guides/basic-authentication.md).

**Error Handling**: Built-in support exists for handling errors at the HTTP layer, distinguishing between handled and unhandled errors. See [Error Handling](concepts/request-handling.md#error-handling) and [How to Map Domain Errors to HTTP Responses](guides/map-domain-errors-to-http-responses.md).

**Streaming**: Request and response bodies can be ZIO streams, so large uploads and downloads do not have to fit in memory. On the server, streaming of request bodies is turned on in the server configuration. See [How to Upload and Download Large Files with Streaming](guides/upload-and-download-large-files.md).

**WebSockets and Server-Sent Events**: Built-in support for [WebSockets](reference/socket/socket.md) and server-sent events allows for the creation of real-time applications. [How to Push Live Updates to the Browser](guides/push-live-updates-to-the-browser.md) compares the two.

**Testkit**: The `zio-http-testkit` module provides [testing utilities](reference/zio-http-testkit/index.md): `TestClient` runs routes in memory without a server, and `TestServer` runs a real server on a free port. See [Testing HTTP Applications](guides/testing-http-apps.md).

**Interoperability**: A handler is a ZIO effect, so existing Scala and Java libraries work inside it: blocking calls through `ZIO.attemptBlocking`, callback-based APIs through `ZIO.async`, and `Future`-based APIs through `ZIO.fromFuture`.

**JSON and Binary Codecs**: Request and response bodies are encoded and decoded with [ZIO Schema](https://zio.dev/zio-schema/) codecs. JSON and Protobuf are built in; other formats, such as Avro or Thrift, work through their ZIO Schema codec modules. See [BinaryCodecs](reference/body/binary_codecs.md).

**Template System**: A built-in [DSL](reference/template.md) facilitates writing HTML templates using Scala code, with [HTMX](guides/build-htmx-pages.md) and [Datastar](reference/datastar-sdk/index.md) integrations for interactive pages.

**OpenAPI Support**: Built-in support is available for generating OpenAPI documentation for HTTP applications, and conversely, for generating HTTP endpoints from OpenAPI documentation. The guide [How to Generate Server and Client Code from an OpenAPI Spec](guides/generate-code-from-openapi.md) shows the second direction, from a spec file to a running server and client.

**TLS**: Both the server and the client support TLS, including mutual TLS. See [Securing Communication with SSL/TLS](guides/securing-communication-with-ssl-tls.md).

**ZIO HTTP CLI**: Command-line applications can be built to interact with HTTP APIs by leveraging the power of [ZIO CLI](https://zio.dev/zio-cli) and ZIO HTTP. See [How to Build a Command-Line Client from Your Endpoints](guides/build-a-command-line-client.md).

**Scala.js**: The client and the `Endpoint` API also run in the browser on Scala.js. See [How to Call a ZIO HTTP API from Scala.js](guides/call-an-api-from-scala-js.md).

## Installation

ZIO HTTP is published for Scala 2.12, 2.13 and 3, and needs JDK 17 or later. To use it, we add the core module to `build.sbt`:

```scala
// ZIO HTTP: HTTP server and client (JVM)
libraryDependencies += "dev.zio" %% "zio-http" % "@VERSION@"
```

The [Installation](installation.md) page lists the other modules, such as the testkit, the code generators and the Datastar SDK, and the Scala.js and shaded variants.

ZIO HTTP has been published under two names:

- Versions `1.0.0.0-RCx` and `2.0.0-RCx`, published as `"io.d11" %% "zhttp"`, come from Dream11, which started ZIO HTTP and donated it to the ZIO organization in 2022. The last of them was published in August 2022.
- Since November 2022, the ZIO organization publishes it as `"dev.zio" %% "zio-http"`: first `0.0.x` versions, then `3.0.0` release candidates from April 2023, and `3.0.0` in September 2024. Current releases are `3.x`.

## Getting Started

ZIO HTTP provides a simple and expressive API for building HTTP applications. It supports both server and client-side APIs. Let's see how simple it is to build a greeting server and call it using the client API.

### Greeting Server

The following example builds a simple greeting server with two routes. The route on the root path responds with a fixed string, and the route on the path `/greet` responds with a greeting based on the query parameter `name`:

```scala mdoc:silent
import zio._
import zio.http._

object GreetingServer extends ZIOAppDefault {
  val routes =
    Routes(
      Method.GET / Root -> handler(Response.text("Greetings at your service")),
      Method.GET / "greet" -> handler { (req: Request) =>
        val name = req.queryOrElse[String]("name", "World")
        Response.text(s"Hello $name!")
      }
    )

  def run = Server.serve(routes).provide(Server.default)
}
```

Each entry in `Routes` pairs a route pattern, such as `Method.GET / "greet"`, with a handler that turns the `Request` into a `Response`. `Server.serve` runs the routes until the program is interrupted, and `Server.default` listens on port 8080. After starting the program with `sbt run`, we can call it from a terminal:

```shell
curl "localhost:8080/greet?name=John"
```

The server answers `Hello John!`. A request without `name` gets `Hello World!`, and a request to a path that no route matches gets `404 Not Found`.

### Greeting Client

The following example calls the greeting server using the ZIO HTTP client:

```scala mdoc:compile-only
import zio._
import zio.http._

object GreetingClient extends ZIOAppDefault {

  val app =
    for {
      client   <- ZIO.serviceWith[Client](_.host("localhost").port(8080))
      request  =  Request.get("greet").addQueryParam("name", "John")
      response <- client.batched(request)
      _        <- response.body.asString.debug("Response")
    } yield ()

  def run = app.provide(Client.default)
}
```

The program prints `Response: Hello John!`. `Client.default` provides a `Client` with a connection pool, and `ZClient#batched` reads the whole response body before it returns.

## Core Concepts at a Glance

The two examples above already use most of the core data types. Each has its own page:

| Concept                     | What it is                                                                                             | Learn more                                                                                                  |
| --------------------------- | ------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------- |
| `Routes` and `Route`        | A collection of routes, and one route: a route pattern plus a handler                                  | [Routing](concepts/routing.md), [Routes](reference/routing/routes.md)                                       |
| `RoutePattern`, `PathCodec` | The method and path a route matches, with typed path parameters such as `int("id")`                    | [RoutePattern](reference/routing/route_pattern.md), [PathCodec](reference/routing/path_codec.md)            |
| `Handler`                   | A function from a request (and path parameters) to a response, possibly effectful                      | [Request Handling](concepts/request-handling.md), [Handler](reference/handler.md)                           |
| `Request`, `Response`       | The HTTP messages, with their `Headers` and `Body`                                                     | [Request](reference/request.md), [Response](reference/response/response.md), [Body](reference/body/body.md) |
| Middleware                  | Cross-cutting behavior around routes, such as CORS, logging, timeouts and authentication               | [Middleware](concepts/middleware.md), [HandlerAspect](reference/aop/handler_aspect.md)                      |
| `Server`                    | Serves `Routes`; configured through `Server.Config`                                                    | [Server](concepts/server.md), [Server reference](reference/server.md)                                       |
| `Client`                    | Sends requests and receives responses; configured through `ZClient.Config`                             | [Client](concepts/client.md), [Client reference](reference/client.md)                                       |
| `Endpoint`                  | A declarative endpoint description: served as a route, documented as OpenAPI, called as a typed client | [Endpoint API](concepts/endpoint.md), [Endpoint reference](reference/endpoint.md)                           |

`Routes` and `Endpoint` are two ways to describe the same HTTP API. With `Routes`, we work directly with `Request` and `Response`, which gives full control and needs no extra description. With an `Endpoint`, we first describe the inputs, outputs and errors as types, and in return get request decoding and validation, OpenAPI documentation, a typed client and a command-line client from that one description. Both can be served by the same server, so a project can start with `Routes` and move to endpoints where they pay off.

## Where to Go Next

The rest of the documentation is organized by what you want to do:

- [Build Your First REST API](./guides/build-your-first-rest-api/index.md) is a step-by-step tutorial: it builds a small books API with path and query parameters, JSON bodies, error responses, a first test and a database.
- The Concepts pages, starting with [Server](concepts/server.md), explain how the pieces fit together.
- The [Reference](reference/overview.md) documents each data type in detail.
- The Guides solve one task each, such as [testing](guides/testing-http-apps.md), [logging requests](guides/log-http-requests.md) or [deploying a server](guides/package-and-deploy-a-server.md).
- The [Examples](examples/index.md) are complete, runnable programs.
- The [FAQ](faq.md) answers common questions, such as how to get started when you are new to ZIO.
