# Request trailers

> Status: decision recorded — **A (defer, status quo)**. Request trailers are
> validated and dropped; handlers do not receive them.

## Current behavior

Both protocols validate request trailers and discard them before the handler
sees the request:

- **HTTP/1.1**: trailers are accepted only on a chunked body with an announced
  `Trailer` header; names, values, section size/count bounds and forbidden
  framing fields (`Content-Length`, `Transfer-Encoding`) are validated. The
  machine emits `Out.Trailers(fields)`, and `H1Transport` drops them.
- **HTTP/2**: trailing `HEADERS` must carry `END_STREAM`, pass name/value and
  forbidden-field validation, and then the field names are ignored/dropped.
- **Model**: `Request` (in the `zio-blocks` http-model dependency) has no
  `trailers` field, so there is nowhere on the request to attach the values.
- **Streaming timing**: with streaming request bodies by default, trailers
  arrive only after the head has been dispatched and the handler is already
  running (or has already returned a response).

## Why this is a model decision

Surfacing request trailers is not a transport bug: it changes the public
request model and handler contract. Any option other than the status quo
requires either a new `Body`-level terminal signal or a change to `Request` in
`zio-blocks` (API and binary-compatibility impact across the ecosystem, plus a
release/dependency bump). Because streaming means trailers are not available at
dispatch time, a field on the immutable `Request` also raises a timing
question: it can only be populated after the body ends.

## Options considered

- **A — status quo (validated and dropped).** Keep current validation and
  dropping on H1 and H2; no model or public API change. Document that handlers
  do not receive request trailers.
- **B — cursor-end trailers.** Carry trailers on the end/terminal signal of the
  request body cursor (or a body-stream completion event), so only handlers
  that consume the body to its end can observe them. Leaves `Request`
  unchanged, but adds a `Body`/cursor contract and is not available to handlers
  that return before reading the body to completion. (HTTP/2 response-first
  cancels the remainder, so no trailers are observed there.)
- **C — `Request.trailers` in `zio-blocks`.** Add a trailers field to the
  `Request` model. Most discoverable for handlers, but requires a `zio-blocks`
  model/API change and release, and has the same late-arrival timing problem
  for an immutable request dispatched before trailers arrive.

## Decision

**A — keep validating and dropping; document that handlers do not receive request trailers; revisit with B first if a concrete use case appears**.
