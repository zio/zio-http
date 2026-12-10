# H2 receive-window violation across many live streams (wire-level)

## Scope

Add one wire-level test that proves the **connection** receive window is enforced
under multiplexing, not just per stream. Today
`H2ReceiveWindowAccountingSpec` covers a single-stream overrun (`RST_STREAM`
`FLOW_CONTROL_ERROR`) and the connection overrun at the `FlowController` unit
level (`connectionExceeded`); what is missing is the end-to-end case: N live
streams, each inside its own 65535 advertised window, whose *sum* exceeds the
1 MiB connection tolerance, driven by a raw client that ignores windows, with
assertions that the server answers `GOAWAY(FLOW_CONTROL_ERROR)`, that no
receive memory grows past the tolerance, and that already-completed sibling
streams kept their responses. Writing it needs a raw client that keeps several
upload streams open simultaneously and reads interleaved frames without
desynchronising the shared HPACK decoder.

## Why deferred

The enforcement code path (`H2Connection.chargeInboundData` →
`connectionFlowControlError`) exists and is unit-tested; what is missing is the
multi-stream wire harness, not behaviour. The `sm058-09` load harness now drives
several streams on one connection, so the harness gap is small — it is
scheduled as follow-up testing work rather than a correctness fix.

## Done when

- The new spec drives `maxConcurrentStreams ≥ 4` uploads past 1 MiB combined
  without ever exceeding any single stream's advertised window.
- It asserts `GOAWAY(FLOW_CONTROL_ERROR)` once, no `RST_STREAM` for the
  offending stream only (connection scope wins), and that a stream completed
  before the overrun still delivered its full response.
- The peak heap delta stays bounded (same sampling approach as the frozen
  single-stream flood cell).
