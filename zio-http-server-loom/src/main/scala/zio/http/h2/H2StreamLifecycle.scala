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

package zio.http.h2

import java.util.concurrent.atomic.AtomicReference

import zio.http.stream.{H2State, H2StreamConfig, H2StreamMachine, In, Out, Phase, Transition}

/**
 * One H2 stream's lifecycle bookkeeping, backed by the pure [[H2StreamMachine]]
 * (RFC 9113 section 5.1 phases).
 *
 * Ownership is deliberately narrow. The machine derives the phase; it does not
 * decide what goes on the wire:
 *
 *   - the engine (`H2Connection`) keeps `highestStreamId`, mux capacity and
 *     `isClosed`, CONTINUATION assembly, HPACK order/size, PRIORITY, timers,
 *     inbound GOAWAY (fatal) and unknown-id (fatal) handling;
 *   - `FlowController` owns the enforced receive windows and `H2Connection` the
 *     only WINDOW_UPDATE send site - see [[H2StreamLifecycle.open]] for why the
 *     machine's windows are unlimited;
 *   - `H2Transport` owns the request body cap and the response writes.
 *
 * The two concurrent feeders are accounted for with `updateAndGet` on an
 * [[java.util.concurrent.atomic.AtomicReference]]: the connection's reader
 * thread feeds every inbound frame
 * (`onHeaders`/`onTrailers`/`onData`/`onAbort`), and the stream's handler
 * virtual thread feeds the local half (`onLocalEnd`). The machine itself is
 * pure, so re-running a transition on a CAS retry is safe and no update is ever
 * lost.
 *
 * `remoteEnded` is sticky, stream-wide bookkeeping: it is set only from a
 * transition whose `Out` carried [[Out.EndStream]], and it is what the
 * connection signals the peer's half-close from. The reader thread feeds the
 * machine before a frame is queued, so this state can already be ahead of the
 * stream's handler: it means "the peer's half has ended", never "this frame is
 * the one that ended it". Per-frame decisions (the request body loop's terminal
 * frame) therefore stay frame-local.
 */
private[h2] final class H2StreamLifecycle private (val streamId: Int, machine: H2StreamMachine) {

  private val stateRef                           = new AtomicReference[H2State](machine.initial)
  @volatile private var endedByPeer: Boolean     = false
  @volatile private var localEndApplied: Boolean = false

  /** The current machine state (a snapshot; the machine never mutates it). */
  def state: H2State = stateRef.get()

  /** The derived RFC 9113 stream phase. */
  def phase: Phase = state.phase

  /** True until the machine has seen the stream's head. */
  def isIdle: Boolean = state.phase == Phase.Idle

  /**
   * True once a transition observed the peer's END_STREAM (`Out.EndStream`).
   * The flag is set inside the CAS update, before the new state is published,
   * so a concurrent body-deadline check cannot observe HalfClosedRemote/Closed
   * before the sticky flag is assigned. A peer RST closes the stream with
   * `Closed` phase without END_STREAM and keeps this false.
   */
  def remoteEnded: Boolean = endedByPeer

  /** True once the local half has been closed by `onLocalEnd`. */
  def localEnded: Boolean = localEndApplied

  /** True when both halves are finished (or the stream was reset). */
  def closed: Boolean = machine.isClosed(state)

  /** Inbound body bytes the machine still wants; `0` once it wants no more. */
  def demand: Int = machine.demand(state)

  /**
   * Feeds one inbound frame exactly as the connection's reader does and reports
   * whether this frame ended the peer's half (`Out.EndStream`).
   *
   * Test-only: production feeds [[onInboundTransition]] and consumes the whole
   * `Out` list; this boolean shape exists for the differential suites.
   *
   * The first frame a stream sees is its head; every later HEADERS frame is
   * trailers (RFC 9113 8.1) and is mapped to [[In.H2Trailers]], never to a
   * second [[In.H2Headers]] - which the machine would reject as a protocol
   * error.
   */
  def onInbound(frame: H2Frame): Boolean =
    onInboundTransition(frame).out.contains(Out.EndStream)

  /**
   * The full transition for one inbound frame. The connection needs the
   * machine's `Out`, not just "did the peer's half end": a frame after
   * END_STREAM is a machine-decided stream error (`Out.ResetStream`), and a
   * connection-scope failure is `Out.GoAway`. Applying those effects where the
   * frame is fed is what keeps one illegal frame from reaching
   * `offerInbound`/the handler and taking every sibling down with it.
   */
  def onInboundTransition(frame: H2Frame): Transition[H2State, Out] =
    frame match {
      case data: H2Frame.Data       => onData(data.data.length, data.endStream)
      case headers: H2Frame.Headers =>
        if (isIdle) onHeaders(headers.endStream) else onTrailers(headers.endStream)
      case _                        => Transition(state, Nil)
    }

  /**
   * `declaredLength` uses `Long.MinValue` for "absent" and `-1L` for
   * "conflicting/malformed".
   */
  def onHeaders(endStream: Boolean, declaredLength: Long = Long.MinValue): Transition[H2State, Out] =
    feed(In.H2Headers(endStream, declaredLength))

  def onTrailers(endStream: Boolean): Transition[H2State, Out] =
    feed(In.H2Trailers(endStream))

  def onData(bytes: Int, endStream: Boolean): Transition[H2State, Out] =
    feed(In.Data(bytes, endStream))

  /** Peer abort: RST_STREAM. Closes quietly, so no echo RST is owed. */
  def onAbort(): Transition[H2State, Out] =
    feed(In.Abort)

  /** GOAWAY with the connection's last-stream-id (connection owns the wire). */
  def onGoAway(lastStreamId: Int): Transition[H2State, Out] =
    feed(In.GoAway(lastStreamId))

  /**
   * The local half finished: the response's terminal frame (HEADERS or DATA
   * carrying END_STREAM) reached the wire. Emits no `Out`; the frame itself was
   * the effect.
   */
  def onLocalEnd(): Transition[H2State, Out] = {
    var result: Transition[H2State, Out] = null
    stateRef.updateAndGet { current =>
      val next = machine.onLocalEnd(current)
      result = next
      next.state
    }
    localEndApplied = true
    result
  }

  private def feed(frame: In): Transition[H2State, Out] = {
    var result: Transition[H2State, Out] = null
    stateRef.updateAndGet { current =>
      val next = machine.onFrame(current, frame)
      result = next
      if (next.out.contains(Out.EndStream)) endedByPeer = true
      next.state
    }
    result
  }
}

private[h2] object H2StreamLifecycle {

  /**
   * Registers a stream's lifecycle with the production configuration.
   *
   * The machine's receive window stays unlimited (`Long.MaxValue`) and
   * `autoWindowUpdate` stays off on purpose: `FlowController` already owns the
   * enforced per-stream and connection receive windows and `H2Connection
   * .writeWindowUpdate` is the only WINDOW_UPDATE emission site, so letting the
   * machine account for windows too would double count and could emit
   * WINDOW_UPDATE frames from a second place. Likewise `maxBodyBytes` stays
   * unlimited because `Connector.maxRequestBodySize` is enforced (with the
   * exact RST_STREAM code and exception the transport promises) while the body
   * is read.
   *
   * What is left for the machine is the framing/lifecycle bookkeeping this
   * class exposes: which HEADERS frame is the head and which is trailers, when
   * the peer's half ended, and when the local half ended.
   */
  def open(streamId: Int): H2StreamLifecycle =
    new H2StreamLifecycle(streamId, new H2StreamMachine(H2StreamConfig(streamId = streamId)))
}
