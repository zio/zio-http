---
id: request_streaming
title: Streaming Request Bodies
---

Request bodies stream by default on every route. A handler receives
`request.body` as a one-shot `Body`: on HTTP/2 the bytes are pulled frame by
frame while the peer is still uploading, and on HTTP/1.1 they are pulled as
de-framed chunks on the connection's virtual thread. There is no route-level
stream opt-in; every route uses the same handler contract.

```scala mdoc:compile-only
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.ResultType._

val upload =
  Route(
    RoutePattern(Method.POST, "/upload"),
    handler { (request: Request) =>
      // Eager terminal read: collects the chunks into one Chunk.
      val bytes = request.body.toChunk
      responseAsResult(Response.text("received " + bytes.length))
    },
  )
```

For incremental consumption without materializing the whole body:

```scala mdoc:compile-only
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.ResultType._

val count =
  Route(
    RoutePattern(Method.POST, "/count"),
    handler { (request: Request) =>
      var bytes = 0L
      request.body.toStream.runForeach { _ => bytes += 1L } match {
        case Right(_)         => responseAsResult(Response.text("received " + bytes))
        case Left(impossible) => throw impossible
      }
    },
  )
```

## Prefetching small declared bodies

`Connector.prefetchThresholdBytes` (default 64 KiB; `0` disables prefetching so
all non-empty bodies stream) is a transport optimization configured by that
public connector knob: when the head declares a fixed `Content-Length` greater
than zero and no larger than `min(prefetchThresholdBytes, effective body limit)`,
the engine reads the body before dispatch. Chunked, unknown-length, and larger
declared bodies stream live.

- A malformed declared `Content-Length` or a declared length over the effective
  limit is rejected at the head before the handler runs (and before
  `100 Continue` on HTTP/1.1).
- Chunked/unknown bodies dispatch at the head; framing or cap errors surface
  while the handler reads (or during the HTTP/1.1 drain before the response is
  written). Malformed chunked input may therefore enter a handler before the
  framing error is discovered; handlers with irreversible side effects should
  read the body or require a declared length first. The engine still answers
  `413`/`400` and closes on HTTP/1.1, or resets that stream on HTTP/2 while the
  connection stays usable for siblings.
- `request.body` is the same `Body` contract either way; prefetching has no
  handler-visible mode switch.

## One-shot bodies and lengths

`request.body.length` returns `zio.blocks.maybe.Maybe[Long]`: it is
`Maybe.present(n)` when the head declares a `Content-Length` (whether the body
was prefetched or streams), and `Maybe.absent` for chunked/unknown-length
bodies. Use `.toOption` when an `Option` is more convenient. The declared length
is also available from the `Content-Length` request header.

| | declared `Content-Length` | chunked / unknown |
|---|---|---|
| `request.body.length` | present (`Maybe.present(n)`) | absent (`Maybe.absent`) |
| reading | one-shot; a second read sees end of stream | one-shot; a second read sees end of stream |
| first byte available | after dispatch when prefetched; as soon as a chunk arrives otherwise | as soon as a chunk arrives |
| receive memory | body size for prefetched requests; one chunk (H1) or the stream flow-control window (H2) while streaming | one chunk (H1) or the stream flow-control window (H2) |
| cap crossing | declared limit rejected at the head; mismatch/reset while streaming otherwise | rejected while reading: `413` (H1) / `RST_STREAM(FLOW_CONTROL_ERROR)` (H2) |

Every **request** body is one-shot. Constructed bodies such as
`Body.fromChunk` or `Body.fromString` remain reusable. A response body that is
the forwarded live `request.body` is the exception: it is still the same
one-shot stream. A handler that needs to read the same request bytes more than
once must materialize them once:

```scala mdoc:compile-only
import zio.http._
import zio.http.ResultType._

def echo(request: Request) = {
  val bytes = request.body.toChunk // pulls to the end
  responseAsResult(Response(status = Status.Ok, body = Body.fromChunk(bytes)))
}
```

Eager terminal operations (`toChunk`, `toArray`, `text`) read the body in bulk
(single-chunk bodies are returned zero-copy), and the declared-length and limit
checks stay in force. Reading a live request body can fail with the public
transport-neutral `RequestBodyException` (`TooLarge`, `Malformed`, `Aborted`);
the engine has already applied the protocol consequence (HTTP/1.1 `413`/`400`
and close, or HTTP/2 stream reset), so let it propagate instead of converting
it into a defect response.

### Forwarding the live request body

Returning `request.body` directly as the response body works on both protocols
and streams the upload to the response without buffering a copy:

```scala mdoc:compile-only
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.ResultType._

val proxy =
  Route(
    RoutePattern(Method.POST, "/forward"),
    handler { (request: Request) =>
      responseAsResult(Response(status = Status.Ok, body = request.body))
    },
  )
```

On HTTP/1.1 the response writer pulls the request cursor through the same
connection; on HTTP/2 the response is framed while the upload is still in
flight. If a handler returns before reading the body and does **not** forward
that body, HTTP/1.1 drains the remainder before responding while HTTP/2 writes
the response first and cancels the upload with `RST_STREAM(NO_ERROR)`. A
handler that wants to transform or inspect the body beyond forwarding should
materialize it (or consume it before returning) rather than reading it twice.

If forwarding fails mid-stream (malformed framing, limit, reset, or a vanished
peer), response bytes may already be on the wire: HTTP/1.1 closes the connection
and HTTP/2 resets the stream. The exact exception is consumed inside the
response writer, so the observable wire outcome is close/reset rather than a
second 413/400 response. If any consumer claims the one-shot request body
before the handler returns it as the response body, the forwarded read is
already at end-of-stream (the HTTP/2 response is framed empty).

### Middleware and wrappers

Middleware or custom wrappers must not pre-read `request.body` and then pass the
original request down: the body is one-shot and the downstream handler would see
an empty body. If a wrapper needs to inspect the bytes (logging, HMAC, request
dump, body rewrite), materialize them once and forward a fresh body on the
request:

```scala mdoc:compile-only
import zio.blocks.chunk.Chunk
import zio.http._

def withReadBody(request: Request)(inspect: Chunk[Byte] => Unit): Request = {
  val bytes = request.body.toChunk
  inspect(bytes)
  request.body(Body.fromChunk(bytes, request.body.contentType))
}
```

The same applies to response bodies. Rebuilding with `Body.fromChunk` turns an
unknown-length/chunked body into a known-length body for request wrappers as
well, and shifts the handler-visible `length` from absent to present; use
`Body.fromStream` (without adding `Content-Length`) if the unknown length must
be preserved for framing or forwarding. Route metadata such as
`Route#bodyLimit` is preserved by `Routes#mapHandlers` /
`Route#withHandler`; custom middleware that wraps handlers should use those
instead of rebuilding routes with `Route(route.pattern, wrapped)`.

For live request-body forwarding, in-tree `requestDump`/`responseDump` wrappers
are identity-tracked so the streamed response still recognises its source
upload. Custom middleware that consumes and rebuilds the body loses that
identity: HTTP/1.1 drains the upload before writing the rebuilt response, and
HTTP/2 cancels the remaining upload after the response. A custom wrapper that
needs live forwarding must forward the original body object untouched;
otherwise treat the wrapper as materializing the body.

## Per-route body limits

`Route#bodyLimit(maxBytes)` narrows the connector's `maxRequestBodySize` for
one route. It is independent route metadata: the effective limit is
`min(connector.maxRequestBodySize, routeLimit)`, so a route can only lower the
connector cap, never raise it. A later `.bodyLimit(...)` call on the same route
replaces the previous route limit.

```scala mdoc:compile-only
import zio.blocks.endpoint.RoutePattern
import zio.http._
import zio.http.ResultType._

val limited =
  Route(
    RoutePattern(Method.POST, "/upload"),
    handler { (request: Request) =>
      val bytes = request.body.toChunk
      responseAsResult(Response.text(bytes.length.toString))
    },
  ).bodyLimit(256L * 1024L) // below the default 1 MiB connector cap
```

To allow a larger body, raise the connector cap as well (for example
`Connector(maxRequestBodySize = 8L * 1024 * 1024)`), then set the route limit.

A body over the limit never hands the handler an over-limit chunk:

| protocol | declared `Content-Length` over the limit | chunked / unknown crossing |
|---|---|---|
| HTTP/1.1 | `413` at the head, before `100 Continue`, connection closes | `413` at the crossing chunk, connection closes |
| HTTP/2 | `RST_STREAM(FLOW_CONTROL_ERROR)` at the head, without draining, before the handler | `RST_STREAM(FLOW_CONTROL_ERROR)` at the crossing frame |

`413` is an HTTP/1.1 response concept; on HTTP/2 the error is the per-stream
reset code and the connection remains usable for siblings, as for the connector
cap.

## Protocol notes

- **HTTP/1.1**: the handler runs on the connection's virtual thread and a pull
  blocks that thread in a socket read. There is no look-ahead queue; a slow
  consumer stops the peer via TCP backpressure. For non-forwarded bodies an
  unread remainder is drained before the response so keep-alive framing is
  unchanged, and pipelined requests behind a streamed body are served in order.
- **HTTP/2**: the per-stream receive window is credited when the handler pulls,
  so a slow consumer stops that stream at its advertised window while siblings
  keep receiving. If the handler returns before `END_STREAM` without forwarding
  the body, the response is written first and the remaining upload is cancelled
  with `RST_STREAM(NO_ERROR)` instead of being drained. A trailing `HEADERS`
  frame racing that reset on a stream the server reset is dropped without
  harming the connection; reusing a normally-completed stream id remains a
  protocol error.
- `Expect: 100-continue` is an HTTP/1.1 concept. The interim `100 Continue` is
  written before the handler pulls the body, unless the head is rejected with
  connection close (for example an over-limit declared body); a non-closing
  rejection such as `404` still sends the interim and discards the body.
- Request trailers are validated and dropped on both protocols, as before;
  handlers do not receive them (decision A,
  `docs/plans/issues/request-trailers.md`).

## Migration

There is no route-level mode switch to remove or add: every route streams, and
`request.body` keeps the same `Body` type. Account for these differences from a
materialised body:

1. `request.body` is one-shot; materialize it once if you need to read it
   twice, and update middleware that reads request bodies to rebuild the body
   before forwarding (see above).
2. `request.body.length` is present only when the head declared it; cap
   enforcement may happen while the handler reads rather than before dispatch.
3. Request-body read failures are `RequestBodyException` values; let them
   propagate so the engine's protocol response/reset is preserved.
4. Repeated `.bodyLimit(...)` calls replace the route limit; use
   `Routes#mapHandlers` / `Route#withHandler` in custom middleware to preserve
   it.

Use `Connector(prefetchThresholdBytes = 0L)` if you want small declared bodies
to stream too, and `Route#bodyLimit` for per-route caps.
