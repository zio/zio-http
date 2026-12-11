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

import zio.http.h2.H2Error

/**
 * Per-stream H2 configuration.
 *
 * The machine's `receiveWindow` defaults to `Long.MaxValue` because it is *not*
 * the enforced inbound window: `FlowController` owns the receive windows and
 * `H2Connection.writeWindowUpdates` is the only WINDOW_UPDATE emission site in
 * production (see [[H2StreamLifecycle.open]]). A finite value plus
 * `autoWindowUpdate` opts a standalone machine into RFC 9113 sections 6.9/6.9.1
 * receiving; the transport itself never enables it, so the two accounting sites
 * cannot double count.
 */
private[http] final case class H2StreamConfig(
  streamId: Int,
  private[stream] sendWindow: Long = H2StreamConfig.DefaultWindow,
  private[stream] connectionSendWindow: Long = H2StreamConfig.DefaultWindow,
  private[stream] receiveWindow: Long = Long.MaxValue,
  private[stream] autoWindowUpdate: Boolean = false,
  private[stream] maxBodyBytes: Long = Long.MaxValue,
  private[stream] maxFrameSize: Int = 16384,
)

private[http] object H2StreamConfig {
  val DefaultWindow: Long = 65535L
}

/**
 * The H2 mapping of [[StreamMachine]]: RFC 9113 stream states plus the
 * per-stream and connection send windows, and an optional receive window.
 *
 * The machine is pure. RST_STREAM, GOAWAY and WINDOW_UPDATE are `Out` values;
 * the driver owns the socket. Peer `RST_STREAM`/EOF close the stream with no
 * error value, matching today's `MuxStream` close.
 */
private[http] final class H2StreamMachine(private[stream] val config: H2StreamConfig)
    extends StreamMachine[H2State, In, Out] {

  def initial: H2State =
    H2State(
      phase = Phase.Idle,
      streamId = config.streamId,
      sendWindow = config.sendWindow,
      connectionSendWindow = config.connectionSendWindow,
      receiveWindow = config.receiveWindow,
      declaredLength = Long.MinValue,
      bodyBytes = 0L,
      draining = false,
      failure = None,
    )

  def onFrame(state: H2State, frame: In): Transition[H2State, Out] =
    if (state.closed) Transition(state, Nil)
    else
      frame match {
        case In.H2Headers(endStream, declaredLength) => onHeaders(state, endStream, declaredLength)
        case In.Data(bytes, endStream)               => onData(state, bytes, endStream)
        case In.H2Trailers(endStream)                => onTrailers(state, endStream)
        case In.WindowUpdate(increment, connection)  => onWindowUpdate(state, increment, connection)
        case In.GoAway(lastStreamId)                 => onGoAway(state, lastStreamId)
        case In.Abort | In.Eof                       => Transition(state.copy(phase = Phase.Closed), Nil)
        case In.H1Head(_, _) => fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "unexpected HTTP/1.1 head")
        case In.ChunkSize(_) =>
          fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "unexpected chunk-size event")
        case In.ChunkEnd => fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "unexpected chunk terminator")
        case In.End      => fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "unexpected end-of-body event")
        case In.EndWithTrailers(_, _) =>
          fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "unexpected HTTP/1.1 trailers")
      }

  def onLocalEnd(state: H2State): Transition[H2State, Out] =
    state.phase match {
      case Phase.Idle             => Transition(state.copy(phase = Phase.Closed), Nil)
      case Phase.Open             => Transition(state.copy(phase = Phase.HalfClosedLocal), Nil)
      case Phase.HalfClosedRemote => Transition(state.copy(phase = Phase.Closed), Nil)
      case Phase.HalfClosedLocal | Phase.Closed | Phase.Failed => Transition(state, Nil)
    }

  /**
   * Inbound demand: bytes the machine wants next, bounded by the receive
   * window, the body cap and one frame.
   */
  def demand(state: H2State): Int =
    state.phase match {
      case Phase.Open | Phase.HalfClosedLocal =>
        val window = math.min(state.receiveWindow, config.maxFrameSize.toLong)
        val budget =
          if (config.maxBodyBytes == Long.MaxValue) window else math.min(window, config.maxBodyBytes - state.bodyBytes)
        clamp(budget)
      case _                                  => 0
    }

  /**
   * Outbound capacity: bytes this stream may send right now, bounded by both
   * send windows and one frame. `0` is the FlowController park condition.
   */
  private[stream] def sendDemand(state: H2State): Int =
    if (state.closed) 0
    else clamp(math.min(math.min(state.sendWindow, state.connectionSendWindow), config.maxFrameSize.toLong))

  /** True when an END_STREAM from the peer has been observed. */
  private[stream] def remoteEnded(state: H2State): Boolean =
    state.phase == Phase.HalfClosedRemote || state.phase == Phase.Closed

  // --------------------------------------------------------------- frames

  private def onHeaders(
    state: H2State,
    endStream: Boolean,
    declaredLength: Long,
  ): Transition[H2State, Out] =
    if (state.phase != Phase.Idle)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "HEADERS on a stream that already has headers")
    else if (declaredLength == -1L)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "conflicting or malformed content-length")
    else if (declaredLength != Long.MinValue && declaredLength > config.maxBodyBytes)
      fail(state, H2Error.Code.FLOW_CONTROL_ERROR, ErrorScope.Stream, "declared body exceeds maxRequestBodySize")
    else if (endStream && declaredLength != Long.MinValue && declaredLength != 0L)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "END_STREAM with a non-zero content-length")
    else {
      val next = state.copy(declaredLength = if (declaredLength < 0L) Long.MinValue else declaredLength)
      if (endStream) Transition(next.copy(phase = remoteEndPhase(state)), List(Out.EndStream))
      else Transition(next.copy(phase = Phase.Open), Nil)
    }

  private def onData(state: H2State, bytes: Int, endStream: Boolean): Transition[H2State, Out] =
    if (state.phase == Phase.Idle)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "DATA before HEADERS")
    else if (bytes < 0)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "negative DATA length")
    else if (state.phase == Phase.HalfClosedRemote)
      fail(state, H2Error.Code.STREAM_CLOSED, ErrorScope.Stream, "DATA after END_STREAM")
    else if (bytes.toLong > config.maxBodyBytes - state.bodyBytes)
      fail(state, H2Error.Code.FLOW_CONTROL_ERROR, ErrorScope.Stream, "request body exceeds maxRequestBodySize")
    else if (bytes.toLong > state.receiveWindow)
      fail(state, H2Error.Code.FLOW_CONTROL_ERROR, ErrorScope.Stream, "DATA exceeds the stream receive window")
    else {
      val received = state.bodyBytes + bytes.toLong
      val window   =
        if (config.autoWindowUpdate) state.receiveWindow
        else state.receiveWindow - bytes.toLong
      val accepted =
        state.copy(
          bodyBytes = received,
          receiveWindow = window,
          phase = if (endStream) remoteEndPhase(state) else state.phase,
        )
      if (endStream && state.declaredLength >= 0L && state.declaredLength != received)
        fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "content-length does not match the received body")
      else {
        val out =
          (if (bytes == 0) Nil else List(Out.Deliver(bytes): Out)) ++
            (if (config.autoWindowUpdate && bytes > 0) List(Out.WindowUpdate(bytes): Out) else Nil) ++
            (if (endStream) List(Out.EndStream: Out) else Nil)
        Transition(accepted, out)
      }
    }

  private def onTrailers(state: H2State, endStream: Boolean): Transition[H2State, Out] =
    if (state.phase == Phase.HalfClosedRemote)
      // RFC 9113 5.1: after the peer's END_STREAM only WINDOW_UPDATE,
      // PRIORITY and RST_STREAM may arrive on the stream; any other frame is a
      // stream error of type STREAM_CLOSED. DATA already answers this way, so
      // the trailers path must not report PROTOCOL_ERROR for the same phase.
      fail(state, H2Error.Code.STREAM_CLOSED, ErrorScope.Stream, "HEADERS after END_STREAM")
    else if (state.phase != Phase.Open && state.phase != Phase.HalfClosedLocal)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "trailers on a non-open stream")
    else if (!endStream)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "trailers must carry END_STREAM")
    else if (state.declaredLength >= 0L && state.declaredLength != state.bodyBytes)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "content-length does not match the received body")
    else Transition(state.copy(phase = remoteEndPhase(state)), List(Out.EndStream))

  private def onWindowUpdate(
    state: H2State,
    increment: Int,
    connectionLevel: Boolean,
  ): Transition[H2State, Out] =
    if (increment <= 0)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Connection, "WINDOW_UPDATE increment must be positive")
    else if (connectionLevel) {
      val next = state.connectionSendWindow + increment.toLong
      if (next > Int.MaxValue.toLong)
        fail(state, H2Error.Code.FLOW_CONTROL_ERROR, ErrorScope.Connection, "connection window exceeded 2^31-1")
      else Transition(state.copy(connectionSendWindow = next), Nil)
    } else if (state.phase == Phase.Idle)
      fail(state, H2Error.Code.PROTOCOL_ERROR, ErrorScope.Stream, "WINDOW_UPDATE on an idle stream")
    else {
      val next = state.sendWindow + increment.toLong
      if (next > Int.MaxValue.toLong)
        fail(state, H2Error.Code.FLOW_CONTROL_ERROR, ErrorScope.Stream, "stream window exceeded 2^31-1")
      else Transition(state.copy(sendWindow = next), Nil)
    }

  private def onGoAway(state: H2State, lastStreamId: Int): Transition[H2State, Out] =
    if (state.streamId > lastStreamId) {
      val failure =
        StreamError.H2(H2Error.Code.REFUSED_STREAM, ErrorScope.Stream, "stream above GOAWAY last-stream-id")
      Transition(state.copy(phase = Phase.Failed, failure = Some(failure)), List(Out.CloseConnection))
    } else Transition(state.copy(draining = true), Nil)

  // --------------------------------------------------------------- helpers

  private def fail(
    state: H2State,
    code: H2Error.Code,
    scope: ErrorScope,
    message: String,
  ): Transition[H2State, Out] = {
    val failure = StreamError.H2(code, scope, message)
    val out     =
      scope match {
        case ErrorScope.Stream     => List(Out.ResetStream(code))
        case ErrorScope.Connection => List(Out.GoAway(state.streamId, code), Out.CloseConnection)
      }
    Transition(state.copy(phase = Phase.Failed, failure = Some(failure)), out)
  }

  private def clamp(value: Long): Int =
    if (value <= 0L) 0 else if (value > Int.MaxValue.toLong) Int.MaxValue else value.toInt

  private def remoteEndPhase(state: H2State): Phase =
    if (state.phase == Phase.HalfClosedLocal) Phase.Closed else Phase.HalfClosedRemote
}
