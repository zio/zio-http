---
id: request-streaming
title: Streaming Request Bodies
---

By default the server reads a whole request body before it runs the route's
handler. That is the right trade-off for the common case: the handler sees a
complete `Body` with a known length, `maxRequestBodySize` can be enforced before
any handler code runs, and a rejected request can be answered without executing
the route.

For uploads that are large, unbounded, or useful before they finish, a route can
opt into streaming:

```scala mdoc:compile-only
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.ResultType._

val upload =
  Route(
    RoutePattern(Method.POST, "/upload"),
    handler { (request: Request) =>
      // `request.body` is a one-shot stream: bytes arrive while the peer is
      // still sending, and `body.length` is None.
      var bytes = 0L
      request.body.toStream.runForeach { _ => bytes += 1L } match {
        case Right(_)         => responseAsResult(Response.text("received " + bytes))
        case Left(impossible) => throw impossible
      }
    },
  ).streamBody
```

`Route(pattern, handler)` is unchanged and keeps the buffered default. Only the
one extra `.streamBody` word opts in.

## One-shot bodies and unknown length

A streamed request body is a live view of the connection, so it follows different
rules from a buffered one:

| | buffered (default) | streamed (`.streamBody`) |
|---|---|---|
| `request.body.length` | known (`Some(n)`) | unknown (`None`) |
| reading | re-runnable; the bytes are already materialised | **one-shot**: second read returns nothing |
| first byte available | after the whole body arrived | as soon as a frame/chunk is dechunked |
| receive memory | up to `maxRequestBodySize` | one chunk (HTTP/1.1) or the flow-control window (HTTP/2) |
| body cap crossing | `413` before the handler | `413` while the handler reads (HTTP/1.1) / `RST_STREAM(FLOW_CONTROL_ERROR)` (HTTP/2) |

The declared length is still available without reading, as the request header:

```scala mdoc:compile-only
import zio.http._

def declaredLength(request: Request): Option[Long] =
  request.headers.rawGet("content-length").toOption.flatMap(_.toLongOption)
```

A handler that needs the bytes must consume them before it returns:

```scala mdoc:compile-only
import zio.http._
import zio.http.ResultType._

def echo(request: Request) = {
  val bytes = request.body.toChunk // pulls to the end
  responseAsResult(Response(status = Status.Ok, body = Body.fromChunk(bytes)))
}
```

Do not return the live request body as the response body. The engine finishes
the request turn (draining the unread remainder on HTTP/1.1, cancelling it with
`RST_STREAM(NO_ERROR)` on HTTP/2 after the response is written) before the
response body is framed; copy the bytes you need instead.

## Early rejection and limits

A streamed route can refuse an upload without reading it. Declared lengths are
decided at the head; undeclared (chunked/streamed) bodies are stopped at the
crossing byte:

```scala mdoc:compile-only
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.ResultType._

val limited =
  Route(
    RoutePattern(Method.POST, "/upload"),
    handler { (request: Request) =>
      // The engine enforces both the connector cap and this route's limit while
      // the body is pulled; a body within the limit reaches the handler.
      val bytes = request.body.toChunk
      responseAsResult(Response.text(bytes.length.toString))
    },
  ).streamBody(8L * 1024 * 1024)
```

`streamBody(maxBytes)` narrows the connector's `maxRequestBodySize` for this
route only. The effective limit is always the smaller of the two. A body over the
limit never hands the handler an over-limit chunk:

| protocol | declared `Content-Length` over the limit | chunked / undeclared crossing |
|---|---|---|
| HTTP/1.1 | `413` at the head, connection closes | `413` at the crossing chunk, connection closes |
| HTTP/2 | `RST_STREAM(FLOW_CONTROL_ERROR)` before the handler | `RST_STREAM(FLOW_CONTROL_ERROR)` at the crossing frame |

`413` is an HTTP/1.1 response concept; on HTTP/2 the error is the reset code, as
for the connector cap.

## The typed body API

`zio.http.body` offers a typed, demand-driven alternative for handlers that want
the body state checked by the compiler. A `TypedRequest[HasBody]` has a
`BodyCursor`; a `TypedRequest[Bodyless]` can be answered directly:

```scala mdoc:compile-only
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.ResultType._
import zio.http.body._

val echo: TypedRequest[HasBody] => BodyResult =
  request => {
    val (drained, bytes) = request.cursor.readAll()
    drained.respond(Response(status = Status.Ok, body = Body.fromChunk(bytes)))
  }

val refuse: TypedRequest[HasBody] => BodyResult =
  request => request.discard(Response.text(Status.PayloadTooLarge, "upload is too large"))

val routes = Routes(
  Route(RoutePattern(Method.POST, "/echo"), handler(echo)).streamBody,
  Route(RoutePattern(Method.POST, "/refuse"), handler(refuse)).streamBody,
)
```

The cursor has four terminal operations:

- `readAll(): (Drained, Chunk[Byte])` — read everything.
- `text(limit): (Drained, String)` — read UTF-8 text, failing with `413` past
  `limit` bytes.
- `drain(): Drained` — consume the rest without keeping it.
- `request.discard(response)` — refuse the body without reading it.

`BodyResult` can only be produced from a `Drained` token or a discard, so
answering before the body is read is a compile error. On a `.streamBody` route
the cursor is served by the live connection; on a buffered route it is served
from the already-materialised body, and `discard` has no wire effect.

## Protocol notes

- **HTTP/1.1**: the handler runs on the connection's virtual thread and a pull
  blocks that thread in a socket read. There is no look-ahead queue; a slow
  consumer stops the peer via TCP backpressure. An unread remainder is drained
  before the response so keep-alive framing is unchanged.
- **HTTP/2**: the per-stream receive window is credited when the handler pulls,
  so a slow consumer stops that stream at its advertised window while siblings
  keep receiving. If the handler returns before `END_STREAM`, the response is
  written first and the remaining upload is cancelled with
  `RST_STREAM(NO_ERROR)` instead of being drained.
- `Expect: 100-continue` is an HTTP/1.1 concept. On a streamed route the interim
  `100 Continue` is written before the handler pulls the body.
- Request trailers are validated and dropped on both protocols, as for buffered
  bodies in v4.

## Migration and rollback

Nothing changes unless a route calls `.streamBody`. Removing it returns the route
to the buffered behaviour: `request.body.length` is known again, the connector
cap is enforced before dispatch, and the body is re-runnable. A handler written
for a buffered body needs no change when it is moved to a streamed route as long
as it consumes the body it needs before returning.
