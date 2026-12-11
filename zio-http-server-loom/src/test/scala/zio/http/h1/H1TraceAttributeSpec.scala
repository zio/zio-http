package zio.http.h1

import zio.test._

/**
 * Bounds of the `fsm_trace` log attribute H1Transport attaches to a fatal
 * decode error: the newest transitions only, and a hard character cap.
 */
object H1TraceAttributeSpec extends ZIOSpecDefault {
  override def spec =
    suite("H1TraceAttributeSpec")(
      test("the fsm_trace attribute keeps only the newest 64 transitions") {
        val trace = new H1Trace(capacity = 256, enabled = true)
        var i     = 0
        while (i < 200) {
          trace.record(H1Trace.State.Headers, H1Trace.Event.Headers, i)
          i += 1
        }

        val attribute = H1Transport.traceAttribute(trace)

        assertTrue(
          attribute.linesIterator.size == 64,
          attribute.startsWith("#137 Headers headers @136"),
          attribute.endsWith("#200 Headers headers @199"),
        )
      },
      test("the fsm_trace attribute is empty while tracing is disabled") {
        val trace = new H1Trace(enabled = false)
        trace.record(H1Trace.State.Headers, H1Trace.Event.ReqLine, 0)

        assertTrue(H1Transport.traceAttribute(trace).isEmpty)
      },
      test("an oversized trace attribute is truncated with a marker") {
        val oversized = List.fill(500)("#1 Headers req-line @0").mkString("\n")

        val truncated = H1Transport.truncateTrace(oversized)

        assertTrue(
          truncated.length == 4096 + "\n...(truncated)".length,
          truncated.endsWith("\n...(truncated)"),
          truncated.startsWith("#1 Headers req-line @0"),
        )
      },
    )
}
