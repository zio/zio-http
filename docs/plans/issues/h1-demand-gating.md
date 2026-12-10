# H1 demand gating

## Scope

Make `H1StreamMachine.demand` the actual read-size contract on the H1 wire.
Today the machine reports `demand` (remaining `Content-Length`, the current
chunk size, or 64 KiB while waiting for a size line) and `H1Transport` applies
the machine's *decisions*, but the read size is still chosen by the decoder's
adaptive buffer, not by `demand`. So a body that the machine wants in small
pieces is still read in whatever the buffer happened to hold, and `demand` is
advisory: pinned by the machine specs, unused by the driver.

The work is to move the read-size decision to `demand` (bounded by the adaptive
buffer's lower and upper bounds) and prove that the decoder still consumes
exactly the framed bytes, that pipelined requests keep their pairing, and that
the `BodyPolicy.Discard` path still consumes exactly the framed body. It is
also the prerequisite for H1 request-body streaming that respects a slow
handler: without demand-gated reads, "stop reading when the handler is full" has
no wire expression.

## Why deferred

It changes read pacing on every connection — the hottest path in the engine and
the one whose regression risk is a hang or a smuggled byte. The stream-machine
stack deliberately preserved the decoder's scanner structure and read loop, and
the frozen `H1DecoderLinearitySpec`/`H1RequestSmugglingSpec` pin the current
pacing. Doing it as its own increment, with a differential read-trace spec,
keeps the blast radius honest.

## Done when

- Reads are sized from `demand` (with the buffer's own bounds), asserted by a
  trace spec that records requested sizes per state.
- `H1DecoderLinearitySpec`, `H1RequestSmugglingSpec`, `H1KeepAliveSpec` and the
  head-first/pipelining specs stay green without edits.
- A slow-consumer H1 spec shows the connection stops reading while the handler
  is full and resumes without losing or duplicating a byte.
