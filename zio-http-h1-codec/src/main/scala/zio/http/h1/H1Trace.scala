/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package zio.http.h1

/**
 * Opt-in, fixed-size ring of request decoder transitions.
 *
 * The request state machine runs one instance per connection and records
 * `(state, event, byteOffset)` into three parallel int arrays. The ring never
 * grows: after `capacity` entries the oldest transition is overwritten, so a
 * long-lived connection keeps the newest story only.
 *
 * Allocation and work are gated by [[enabled]]: when tracing is off (the
 * default, see [[H1Trace.Enabled]]) [[record]] is a single not-taken branch and
 * the arrays are not allocated at all. Strings are only built by [[dump]], on
 * the fatal error path or from a test, never per transition.
 *
 * An instance is confined to one connection thread, so the ring needs no
 * synchronization.
 */
private[h1] final class H1Trace(
  val capacity: Int = H1Trace.DefaultCapacity,
  val enabled: Boolean = H1Trace.Enabled,
) {
  require(capacity > 0, "trace capacity must be positive: " + capacity.toString)

  private val states: Array[Int]  = if (enabled) new Array[Int](capacity) else null
  private val events: Array[Int]  = if (enabled) new Array[Int](capacity) else null
  private val offsets: Array[Int] = if (enabled) new Array[Int](capacity) else null

  /** Next slot to write; only meaningful once `recorded >= capacity`. */
  private var next: Int = 0

  /** Transitions seen since construction, including overwritten ones. */
  private var recordedCount: Long = 0L

  /**
   * Records one transition. No-op (one predictable branch) when tracing is off.
   */
  def record(state: Int, event: Int, offset: Int): Unit =
    if (enabled) {
      val slot = next
      states(slot) = state
      events(slot) = event
      offsets(slot) = offset
      next = if (slot + 1 == capacity) 0 else slot + 1
      recordedCount += 1L
    }

  /** Number of transitions currently retained in the ring. */
  def size: Int = if (recordedCount < capacity.toLong) recordedCount.toInt else capacity

  /** Total transitions seen; 0 while tracing is disabled. */
  def recorded: Long = recordedCount

  /**
   * Renders the newest [[H1Trace.DefaultDumpLimit]] transitions, oldest first,
   * one `"<seq> <state> <event> @<offset>"` line each. The offset is a byte
   * position in the decoder buffer at the moment of the transition.
   */
  def dump(): String = dump(H1Trace.DefaultDumpLimit)

  /**
   * Renders the newest `limit` retained transitions, oldest first. `limit <= 0`
   * and an empty ring both render as the empty string.
   */
  def dump(limit: Int): String = {
    val retained = size
    if (retained == 0 || limit <= 0) ""
    else {
      val shown  = math.min(retained, limit)
      val first  = retained - shown
      val oldest = if (recordedCount <= capacity.toLong) 0 else next
      val out    = new java.lang.StringBuilder(shown * 32)
      var i      = 0
      while (i < shown) {
        val index = (oldest + first + i) % capacity
        val seq   = recordedCount - retained + first + i + 1L
        out
          .append('#')
          .append(seq)
          .append(' ')
          .append(H1Trace.State.name(states(index)))
          .append(' ')
          .append(H1Trace.Event.name(events(index)))
          .append(" @")
          .append(offsets(index))
        if (i + 1 < shown) out.append('\n')
        i += 1
      }
      out.toString
    }
  }
}

private[h1] object H1Trace {

  /** System property that turns the per-connection transition ring on. */
  final val PropertyName: String = "zio.http.fsm.trace"

  /** Read once when this object initialises; never re-read per connection. */
  final val Enabled: Boolean = java.lang.Boolean.getBoolean(PropertyName)

  final val DefaultCapacity: Int  = 256
  final val DefaultDumpLimit: Int = 64

  private val disabled = new H1Trace(DefaultCapacity, enabled = false)

  /**
   * The trace to install on a new decoder: one private ring while tracing is
   * enabled, otherwise the shared allocation-free instance.
   */
  def forConnection(): H1Trace = if (Enabled) new H1Trace() else disabled

  /** Request states of the resumable decoder, as ring ids. */
  object State {
    final val ReqLine: Int      = 0
    final val Headers: Int      = 1
    final val AfterHeaders: Int = 2
    final val BodyFixed: Int    = 3
    final val ChunkSize: Int    = 4
    final val ChunkData: Int    = 5
    final val ChunkTrailer: Int = 6

    private val names =
      Array("ReqLine", "Headers", "AfterHeaders", "BodyFixed", "ChunkSize", "ChunkData", "ChunkTrailer")

    def name(id: Int): String = if (id >= 0 && id < names.length) names(id) else "State" + id.toString
  }

  /** What moved the decoder into the recorded state. */
  object Event {
    final val ReqLine: Int = 0
    final val Headers: Int = 1
    final val Body: Int    = 2
    final val Chunk: Int   = 3
    final val Emit: Int    = 4
    final val Error: Int   = 5

    private val names = Array("req-line", "headers", "body", "chunk", "emit", "error")

    def name(id: Int): String = if (id >= 0 && id < names.length) names(id) else "event" + id.toString
  }
}
