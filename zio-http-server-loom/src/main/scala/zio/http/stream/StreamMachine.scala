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

package zio.http.stream

import zio.http.h1.{H1Error, H1Header, H1Headers}
import zio.http.h2.H2Error

/**
 * The lifecycle phase shared by every HTTP stream.
 *
 * H2 maps exactly onto RFC 9113 section 5.1. H1 is the degenerate case: one
 * implicit stream whose remote half closes when the framed request body ends
 * and whose local half closes when the single response is written.
 */
private[http] sealed trait Phase extends Product with Serializable

private[http] object Phase {

  /** No head has been read yet (RFC 9113 "idle"). */
  case object Idle extends Phase

  /** Both directions are live. */
  case object Open extends Phase

  /** The peer finished sending; the local response may still be in flight. */
  case object HalfClosedRemote extends Phase

  /** The local response finished; peer data may still be in flight. */
  case object HalfClosedLocal extends Phase

  /** Both halves finished, or the stream was reset/aborted cleanly. */
  case object Closed extends Phase

  /** A terminal protocol/framing error was recorded. */
  case object Failed extends Phase
}

/**
 * Immutable protocol state after a transition.
 *
 * A state is terminal when [[closed]] is true: `Closed` (clean EOF, abort,
 * RST_STREAM, local+remote completion) or `Failed` (a [[StreamError]] value).
 * Terminal states absorb every further event, which makes close idempotent.
 */
private[http] sealed trait StreamState extends Product with Serializable {
  def phase: Phase

  /** Body bytes accepted from the peer so far. */
  def bodyBytes: Long

  /**
   * The terminal error, if any. Errors are values; the machine never throws.
   */
  def failure: Option[StreamError]

  private[stream] final def closed: Boolean = failure.isDefined || phase == Phase.Closed || phase == Phase.Failed

  private[stream] final def failed: Boolean = failure.isDefined
}

/**
 * H1 state: framing resolved once at the head, body accounting after it.
 *
 * Fixed bodies count down `remaining`; chunked bodies alternate a
 * [[In.ChunkSize]] with exactly that many [[In.Data]] bytes and an
 * [[In.ChunkEnd]], then finish with `ChunkSize(0)` and [[In.EndWithTrailers]].
 */
private[http] final case class H1State(
  phase: Phase,
  private[stream] method: String,
  framing: zio.http.h1.H1BodyFraming,
  private[stream] remaining: Long,
  private[stream] chunkRemaining: Long,
  private[stream] chunksStarted: Int,
  private[stream] inChunk: Boolean,
  private[stream] sawTerminalChunk: Boolean,
  bodyBytes: Long,
  private[stream] announcedTrailers: Set[String],
  expectContinue: Boolean,
  failure: Option[StreamError],
) extends StreamState

private[http] object H1State {
  val initial: H1State =
    H1State(
      phase = Phase.Idle,
      method = "",
      framing = zio.http.h1.H1BodyFraming.Empty,
      remaining = 0L,
      chunkRemaining = 0L,
      chunksStarted = 0,
      inChunk = false,
      sawTerminalChunk = false,
      bodyBytes = 0L,
      announcedTrailers = Set.empty[String],
      expectContinue = false,
      failure = None,
    )
}

/**
 * H2 state: RFC 9113 section 5.1 phase plus per-stream and connection send
 * windows and an optional receive window (see [[H2StreamConfig]]).
 *
 * `declaredLength` uses `Long.MinValue` for "absent": no Content-Length header,
 * or one that does not apply to this stream.
 */
private[http] final case class H2State(
  phase: Phase,
  private[stream] streamId: Int,
  private[stream] sendWindow: Long,
  private[stream] connectionSendWindow: Long,
  receiveWindow: Long,
  private[stream] declaredLength: Long,
  bodyBytes: Long,
  private[stream] draining: Boolean,
  failure: Option[StreamError],
) extends StreamState

/**
 * One inbound protocol event.
 *
 * The ADT is deliberately protocol-neutral: each machine accepts the events
 * that are meaningful for its wire format and reports every other event as a
 * protocol error value. H1 adapters translate `H1Decoder` output into
 * `H1Head`/`Data`/`ChunkSize`/`ChunkEnd`/`End`/`EndWithTrailers`; H2 adapters
 * translate `H2Frame` into `H2Headers`/`Data`/`H2Trailers`/`WindowUpdate`/
 * `GoAway`/`Abort`.
 */
private[http] sealed trait In extends Product with Serializable

private[http] object In {

  /** H1 request head: the machine resolves Content-Length/chunked itself. */
  final case class H1Head(method: String, headers: H1Headers) extends In

  /**
   * H2 request HEADERS, after HPACK decoding. `declaredLength` uses
   * `Long.MinValue` for "absent" and `-1L` for "conflicting/malformed".
   */
  final case class H2Headers(endStream: Boolean, declaredLength: Long) extends In

  /** Body bytes, already de-framed by the codec (CL slice or one chunk). */
  final case class Data(bytes: Int, endStream: Boolean = false) extends In

  /** H1 chunk-size line. `0` opens the trailer section. */
  final case class ChunkSize(size: Long) extends In

  /** H1 CRLF terminating one chunk's data. */
  case object ChunkEnd extends In

  /**
   * H1 end of a fixed-length body (rarely sent; zero-length ends at the head).
   */
  case object End extends In

  /** H1 terminal chunk plus trailers (empty list when none were sent). */
  final case class EndWithTrailers(trailers: List[H1Header], sectionBytes: Int) extends In

  /** H2 trailing HEADERS. */
  final case class H2Trailers(endStream: Boolean) extends In

  /** Peer abort: H2 RST_STREAM, or an H1 socket error/timeout. */
  case object Abort extends In

  /** Clean TCP EOF. */
  case object Eof extends In

  /** H2 WINDOW_UPDATE; `connectionLevel` selects the connection window. */
  final case class WindowUpdate(increment: Int, connectionLevel: Boolean = false) extends In

  /** H2 GOAWAY; streams above `lastStreamId` were not processed. */
  final case class GoAway(lastStreamId: Int) extends In
}

/**
 * One outbound effect the driver must perform. The machine never writes; it
 * returns values and the transport turns them into bytes/frames.
 */
private[http] sealed trait Out extends Product with Serializable

private[http] object Out {

  /** H1 interim `100 Continue` (only when the body will actually be read). */
  case object Continue100 extends Out

  /** Deliver `bytes` body bytes to the application. */
  final case class Deliver(bytes: Int) extends Out

  /** Deliver H1 request trailer fields (chunked only). */
  final case class Trailers(trailers: List[H1Header]) extends Out

  /** END_STREAM / H1 terminal chunk. */
  case object EndStream extends Out

  /** H2 RST_STREAM with the given code. */
  final case class ResetStream(code: H2Error.Code) extends Out

  /** H2 WINDOW_UPDATE the receiver owes the peer. */
  final case class WindowUpdate(increment: Int) extends Out

  /** H1 terminal error response (400/413/417), then close. */
  final case class Respond(status: Int) extends Out

  /** Close the H1 connection after the current message. */
  case object CloseConnection extends Out

  /** H2 GOAWAY for a connection-scoped error. */
  final case class GoAway(lastStreamId: Int, code: H2Error.Code) extends Out
}

/** Where an H2 error applies: one stream or the whole connection. */
private[http] sealed trait ErrorScope extends Product with Serializable

private[http] object ErrorScope {
  case object Stream     extends ErrorScope
  case object Connection extends ErrorScope
}

/**
 * A terminal protocol error as a value.
 *
 * H1 errors keep the codec's [[H1Error]] so the adapter can reproduce today's
 * status mapping (417/413/400) exactly. H2 errors keep the RFC 9113 code and
 * its scope, which decides RST_STREAM versus GOAWAY.
 */
private[http] sealed trait StreamError extends Product with Serializable {
  def message: String
  def h1Error: Option[H1Error]
  def h2Code: Option[H2Error.Code]
  def h2Scope: Option[ErrorScope]

  /** H1 terminal status for this error, or -1 for H2-only errors. */
  final def h1Status: Int =
    h1Error match {
      case Some(_: H1Error.UnsupportedExpectation) => 417
      case Some(_: H1Error.BodyTooLarge)           => 413
      case Some(_: H1Error.RetentionOverflow)      => 413
      case Some(_)                                 => 400
      case None                                    => -1
    }
}

private[http] object StreamError {
  final case class H1(error: H1Error) extends StreamError {
    def message: String              = error.message
    def h1Error: Option[H1Error]     = Some(error)
    def h2Code: Option[H2Error.Code] = None
    def h2Scope: Option[ErrorScope]  = None
  }

  final case class H2(code: H2Error.Code, scope: ErrorScope, message: String) extends StreamError {
    def h1Error: Option[H1Error]     = None
    def h2Code: Option[H2Error.Code] = Some(code)
    def h2Scope: Option[ErrorScope]  = Some(scope)
  }
}

/**
 * Result of one transition.
 *
 * `state.failure` carries the error value; `out` is the ordered list of effects
 * the driver must apply. No exception path exists.
 */
private[http] final case class Transition[S <: StreamState, O <: Out](state: S, out: List[O]) {
  private[stream] def error: Option[StreamError] = state.failure
}

/**
 * Sans-IO stream state machine shared by H1 and H2 (design 6).
 *
 * Contract:
 *   - `onFrame` is total and pure: every `(state, frame)` pair returns a
 *     transition, never throws, and never touches a socket or a thread.
 *   - terminal states absorb input; `onFrame` on a closed state returns that
 *     state with no output, so close is idempotent.
 *   - `demand` is the number of inbound body bytes the machine wants next; `0`
 *     means "stop reading". It is never negative and is `0` when closed.
 *   - `onLocalEnd` is fed by the driver once the response has been written; it
 *     closes the local half without inventing an inbound frame.
 */
private[http] trait StreamMachine[S <: StreamState, I <: In, O <: Out] {
  def initial: S

  def onFrame(state: S, frame: I): Transition[S, O]

  def onLocalEnd(state: S): Transition[S, O]

  /**
   * Inbound body demand: bytes the machine wants next.
   *
   * `0` means "stop reading". The H1 driver derives its socket read length and
   * streaming pull budget from it (bounded by the read buffer, retention room
   * and route body allowance); the H2 receive side stays `FlowController`-owned
   * while `sendDemand` gates outbound windows.
   */
  def demand(state: S): Int

  def isClosed(state: S): Boolean = state.closed
}
