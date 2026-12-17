# H2 streaming request bodies

> Status: implemented by the stream-default work (`docs/plans/h2-streaming-request-bodies-design.md`). The "Today" and dequeue-credit notes below are the original problem statement; the implemented design streams both protocols by default with documented consumer-paced per-stream credit and connection credit at queue time.

## Scope

Hand an H2 request body to the handler incrementally instead of materializing
it. Today `H2Transport.decodeRequest` builds the request with
`Body.fromChunk(readRequestBody(...))`: the whole body is buffered (bounded by
`maxRequestBodySize`) before routing finishes, so a handler cannot start work
on the first bytes, cannot reject a large upload without reading it, and
receive-side memory for one stream is the body size. H1 already streams through
`H1BodySink` and the machine's `Out.Deliver` counts; H2 has the machine events
(`In.Data`) but no sink equivalent. The work is to introduce an H2 body sink
that applies `Out.Deliver`/`Out.EndStream` to a `Body` stream, keep the
per-stream cap and the `FLOW_CONTROL_ERROR` reset codes byte-identical, and keep
credit at the dequeue point (not at handler consumption) so the bound
documented in `load-evidence.md` still holds.

## Why deferred

It is a behavioural change to the request model and the handler contract
(`Request.body` from chunk-backed to streaming), not a refactor: it needs its
own differential spec against `H2BodyBoundSpec`/`StreamingEdgeSpec`, an
interaction review with the request timer and the send-window park, and a
decision about what a handler sees after it stops reading. It was explicitly
out of scope for the stream-machine stack, which had to keep wire parity except
for the deliberate receive-credit change.

## Done when

- A handler sees the first body bytes before the last DATA frame arrives
  (asserted with a slow-client spec and handler-side timestamps).
- `maxRequestBodySize` still resets with `RST_STREAM(FLOW_CONTROL_ERROR)` at the
  crossing byte, and a declared-vs-received mismatch still resets with
  `PROTOCOL_ERROR`.
- Credit is still emitted at dequeue, so the trickle bound and the 1 MiB upload
  cells stay green unchanged.
