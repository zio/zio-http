import ThemedImage from '@theme/ThemedImage';

# Request Handling

Understanding how requests flow through a ZIO HTTP application helps you structure your code and debug issues. This page explains the request lifecycle from arrival to response.

## The Request-Response Cycle

When an HTTP request arrives at your server:

1. The server receives the raw bytes from the network
2. ZIO HTTP parses the bytes into a `Request` object
3. The request is matched against your defined routes
4. If a route matches, the handler processes the request and produces a `Response`
5. If no route matches, a 404 response is generated
6. The response is serialized and sent back to the client

<ThemedImage
  alt="Six boxes. Top row, left to right: Server reads a Request; Route lookup picks a route, or notFound (404); Middleware incoming steps; then the Handler, which returns a Response. Bottom row, right to left: Middleware outgoing steps; Server writes the Response. Notes: route lookup runs first, so middleware that rewrites the path cannot change which route matches; middleware wraps every route's handler and notFound, so a 404 passes through it too; middleware can answer on its own, and then the handler does not run."
  sources={{
    light: '/img/request-lifecycle-light.svg',
    dark: '/img/request-lifecycle-dark.svg',
  }}
/>

A request is matched to a route first; middleware then runs around the chosen handler, on the way in and on the way out.

## Handlers

A `Handler` is a function from an input to an output that may be effectful and may fail. In a route, the input is the `Request` (plus any path parameters) and the output is a `Response`. The simplest handler ignores the request:

```scala mdoc:compile-only
import zio.http._

val simple = handler(Response.text("Hello"))
```

More typically, handlers inspect the request to produce a response:

```scala mdoc:compile-only
import zio.http._

val greeting = handler { (req: Request) =>
  val name = req.queryOrElse[String]("name", "World")
  Response.text(s"Hello, $name!")
}
```

Handlers can be effectful, performing database queries, calling external services, or any other ZIO operation:

```scala mdoc:compile-only
import zio._
import zio.http._

def getUser(id: String): ZIO[Any, Throwable, String] = ???

val userHandler = handler { (id: String, req: Request) =>
  getUser(id).map(user => Response.text(user))
}
```

## Error Handling

Errors in handlers are categorized as:

**Handled errors** - Errors that have been converted to HTTP responses. These are represented as `Response` values with appropriate status codes.

**Unhandled errors** - Errors that haven't been converted to responses yet. Before serving routes, you must handle all errors using methods like `handleError` or `handleErrorCause`. `handleError` sees only typed failures; a defect (an unexpected exception or a `ZIO.die`) reaches only `handleErrorCause`, and otherwise the server answers 500 Internal Server Error.

```scala mdoc:compile-only
import zio._
import zio.http._

val routes = Routes(
  Method.GET / "might-fail" -> handler {
    ZIO.fail(new Exception("oops")).map(_ => Response.ok)
  }
).handleError { error =>
  Response.text(s"Error: ${error.getMessage}").status(Status.InternalServerError)
}
```

To map each case of your own error type to its own status code, see [How to Map Domain Errors to HTTP Responses](../guides/map-domain-errors-to-http-responses.md).

## Request Context

Handlers can access contextual information through:

- **Path parameters** - Values extracted from the URL path (e.g., the `id` in `Method.GET / "users" / int("id")`)
- **Query parameters** - Key-value pairs from the URL query string
- **Headers** - Request headers for content negotiation, authentication, etc.
- **Body** - The request body for POST/PUT/PATCH requests

ZIO HTTP provides typed access to all of these. Path parameters and the inputs of an `Endpoint` are validated before your handler runs. With `Request#query` you receive an `Either` and decide what to do with a parsing error, while `Request#queryOrElse` falls back to its default value.

## The Handler Environment

Handlers can require services from the ZIO environment, allowing dependency injection:

```scala mdoc:compile-only
import zio._
import zio.http._

trait UserService {
  def findUser(id: String): Task[Option[String]]
}

val userHandler = handler { (id: String, req: Request) =>
  ZIO.serviceWithZIO[UserService](_.findUser(id)).map {
    case Some(user) => Response.text(user)
    case None       => Response.notFound
  }
}
```

The required services are tracked in the route's type signature, ensuring all dependencies are provided before the server starts.

For more details on handlers, see the [Handler Reference](./../reference/handler.md).
