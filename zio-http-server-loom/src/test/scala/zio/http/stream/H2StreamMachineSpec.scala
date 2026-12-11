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

import zio._
import zio.test._

import zio.http.h2.H2Error

/**
 * Differential corpus for [[H2StreamMachine]].
 *
 * Expected values replicate the rules currently implemented by `H2Transport`
 * (body cap, content-length mismatch, trailers) and RFC 9113 section 5.1/6.9
 * for the stream phases and windows.
 */
object H2StreamMachineSpec extends ZIOSpecDefault {

  private val open   = H2StreamConfig(streamId = 1, maxBodyBytes = 1024L)
  private val capped = H2StreamConfig(streamId = 1, maxBodyBytes = 10L)

  private def run(
    events: List[In],
    machine: H2StreamMachine = new H2StreamMachine(open),
  ): (H2State, List[Out]) = {
    var state = machine.initial
    var out   = List.empty[Out]
    val it    = events.iterator
    while (it.hasNext) {
      val transition = machine.onFrame(state, it.next())
      state = transition.state
      out = out ++ transition.out
    }
    (state, out)
  }

  private def code(state: H2State): Option[H2Error.Code] =
    state.failure.flatMap(_.h2Code)

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2StreamMachineSpec")(
      suite("RFC 9113 stream states")(
        test("HEADERS without END_STREAM opens the stream") {
          val (state, out) = run(List(In.H2Headers(endStream = false, declaredLength = 5L)))
          assertTrue(
            state.phase == Phase.Open,
            out.isEmpty,
            new H2StreamMachine(open).demand(state) == 1024,
          )
        },
        test("HEADERS with END_STREAM half-closes the remote side") {
          val (state, out) = run(List(In.H2Headers(endStream = true, declaredLength = Long.MinValue)))
          assertTrue(
            state.phase == Phase.HalfClosedRemote,
            out == List(Out.EndStream),
            new H2StreamMachine(open).demand(state) == 0,
            new H2StreamMachine(open).remoteEnded(state),
          )
        },
        test("DATA with END_STREAM half-closes the remote side") {
          val (state, out) =
            run(List(In.H2Headers(endStream = false, declaredLength = 5L), In.Data(5, endStream = true)))
          assertTrue(
            state.phase == Phase.HalfClosedRemote,
            state.bodyBytes == 5L,
            out == List(Out.Deliver(5), Out.EndStream),
          )
        },
        test("onLocalEnd after the remote end closes both halves") {
          val machine = new H2StreamMachine(open)
          val remote  =
            machine.onFrame(machine.initial, In.H2Headers(endStream = true, declaredLength = Long.MinValue)).state
          val local   = machine.onLocalEnd(remote)
          assertTrue(local.state.phase == Phase.Closed, machine.isClosed(local.state), local.out.isEmpty)
        },
        test("onLocalEnd first yields half-closed(local), then peer END_STREAM closes") {
          val machine = new H2StreamMachine(open)
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val local   = machine.onLocalEnd(headers).state
          val closed  =
            machine.onFrame(local, In.Data(0, endStream = true)).state
          assertTrue(
            local.phase == Phase.HalfClosedLocal,
            !machine.isClosed(local),
            closed.phase == Phase.Closed,
            machine.isClosed(closed),
          )
        },
        test("DATA after END_STREAM is STREAM_CLOSED") {
          val (state, out) =
            run(List(In.H2Headers(endStream = true, declaredLength = Long.MinValue), In.Data(1, endStream = false)))
          assertTrue(
            state.phase == Phase.Failed,
            code(state).contains(H2Error.Code.STREAM_CLOSED),
            out == List(Out.EndStream, Out.ResetStream(H2Error.Code.STREAM_CLOSED)),
          )
        },
      ),
      suite("content-length rules")(
        test("a matching content-length is accepted") {
          val (state, out) =
            run(List(In.H2Headers(endStream = false, declaredLength = 3L), In.Data(3, endStream = true)))
          assertTrue(state.phase == Phase.HalfClosedRemote, out == List(Out.Deliver(3), Out.EndStream))
        },
        test("a content-length mismatch resets with PROTOCOL_ERROR") {
          val (state, out) =
            run(List(In.H2Headers(endStream = false, declaredLength = 5L), In.Data(4, endStream = true)))
          assertTrue(
            state.phase == Phase.Failed,
            code(state).contains(H2Error.Code.PROTOCOL_ERROR),
            out.contains(Out.ResetStream(H2Error.Code.PROTOCOL_ERROR)),
          )
        },
        test("END_STREAM with a non-zero content-length resets with PROTOCOL_ERROR") {
          val (state, _) = run(List(In.H2Headers(endStream = true, declaredLength = 3L)))
          assertTrue(code(state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
        test("a conflicting duplicate content-length resets with PROTOCOL_ERROR") {
          val (state, _) = run(List(In.H2Headers(endStream = false, declaredLength = -1L)))
          assertTrue(code(state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
        test("a negative content-length with END_STREAM resets with PROTOCOL_ERROR") {
          val (state, _) = run(List(In.H2Headers(endStream = true, declaredLength = -5L)))
          assertTrue(
            code(state).contains(H2Error.Code.PROTOCOL_ERROR),
            state.failure.exists(_.message == "END_STREAM with a non-zero content-length"),
          )
        },
        test("a negative content-length without END_STREAM is treated as absent") {
          val (state, _) = run(List(In.H2Headers(endStream = false, declaredLength = -5L)))
          assertTrue(state.failure.isEmpty, state.declaredLength == Long.MinValue)
        },
        test("a declared body over maxRequestBodySize resets with FLOW_CONTROL_ERROR") {
          val machine      = new H2StreamMachine(capped)
          val (state, out) = run(List(In.H2Headers(endStream = false, declaredLength = 11L)), machine)
          assertTrue(
            code(state).contains(H2Error.Code.FLOW_CONTROL_ERROR),
            out == List(Out.ResetStream(H2Error.Code.FLOW_CONTROL_ERROR)),
          )
        },
        test("received bytes over maxRequestBodySize reset with FLOW_CONTROL_ERROR") {
          val (state, _) =
            run(
              List(In.H2Headers(endStream = false, declaredLength = Long.MinValue), In.Data(11)),
              new H2StreamMachine(capped),
            )
          assertTrue(code(state).contains(H2Error.Code.FLOW_CONTROL_ERROR))
        },
      ),
      suite("flow control")(
        test("a finite receive window is consumed and exhaustion resets with FLOW_CONTROL_ERROR") {
          val machine = new H2StreamMachine(
            open.copy(receiveWindow = 10L, autoWindowUpdate = false),
          )
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val after   = machine.onFrame(headers, In.Data(10)).state
          val failed  = machine.onFrame(after, In.Data(1))
          assertTrue(
            after.phase == Phase.Open,
            after.receiveWindow == 0L,
            machine.demand(after) == 0,
            code(failed.state).contains(H2Error.Code.FLOW_CONTROL_ERROR),
            failed.out.contains(Out.ResetStream(H2Error.Code.FLOW_CONTROL_ERROR)),
          )
        },
        test("autoWindowUpdate replenishes the receive window and emits WINDOW_UPDATE") {
          val machine = new H2StreamMachine(
            open.copy(receiveWindow = 10L, autoWindowUpdate = true),
          )
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val result  = machine.onFrame(headers, In.Data(10))
          assertTrue(
            result.state.receiveWindow == 10L,
            result.out == List(Out.Deliver(10), Out.WindowUpdate(10)),
            machine.demand(result.state) == 10,
          )
        },
        test("send demand is zero at window exhaustion and recovers on WINDOW_UPDATE") {
          val machine = new H2StreamMachine(open.copy(sendWindow = 0L))
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val updated = machine.onFrame(headers, In.WindowUpdate(100))
          assertTrue(
            machine.sendDemand(headers) == 0,
            machine.sendDemand(updated.state) == 100,
          )
        },
        test("connection-level window exhaustion also blocks sends") {
          val machine = new H2StreamMachine(open.copy(connectionSendWindow = 0L))
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          assertTrue(machine.sendDemand(headers) == 0)
        },
        test("a stream window past 2^31-1 is a stream FLOW_CONTROL_ERROR") {
          val machine = new H2StreamMachine(open)
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val result  = machine.onFrame(headers, In.WindowUpdate(Int.MaxValue))
          assertTrue(
            code(result.state).contains(H2Error.Code.FLOW_CONTROL_ERROR),
            result.state.failure.exists(_.h2Scope.contains(ErrorScope.Stream)),
          )
        },
        test("a connection window past 2^31-1 is a connection error with GOAWAY") {
          val machine = new H2StreamMachine(open)
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val result  = machine.onFrame(headers, In.WindowUpdate(Int.MaxValue, connectionLevel = true))
          assertTrue(
            code(result.state).contains(H2Error.Code.FLOW_CONTROL_ERROR),
            result.state.failure.exists(_.h2Scope.contains(ErrorScope.Connection)),
            result.out.contains(Out.GoAway(1, H2Error.Code.FLOW_CONTROL_ERROR)),
          )
        },
        test("a non-positive WINDOW_UPDATE is a connection PROTOCOL_ERROR") {
          val machine = new H2StreamMachine(open)
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val result  = machine.onFrame(headers, In.WindowUpdate(0))
          assertTrue(code(result.state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
      ),
      suite("trailers")(
        test("trailing HEADERS with END_STREAM half-close the remote side") {
          val (state, out) =
            run(
              List(
                In.H2Headers(endStream = false, declaredLength = 3L),
                In.Data(3),
                In.H2Trailers(endStream = true),
              ),
            )
          assertTrue(state.phase == Phase.HalfClosedRemote, out == List(Out.Deliver(3), Out.EndStream))
        },
        test("trailing HEADERS without END_STREAM reset with PROTOCOL_ERROR") {
          val (state, _) =
            run(List(In.H2Headers(endStream = false, declaredLength = Long.MinValue), In.H2Trailers(endStream = false)))
          assertTrue(code(state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
        test("trailers on an idle stream reset with PROTOCOL_ERROR") {
          val (state, _) = run(List(In.H2Trailers(endStream = true)))
          assertTrue(code(state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
        test("trailers after the peer's END_STREAM reset with STREAM_CLOSED, not PROTOCOL_ERROR") {
          val (state, _) =
            run(List(In.H2Headers(endStream = true, declaredLength = 0L), In.H2Trailers(endStream = true)))
          assertTrue(
            state.phase == Phase.Failed,
            code(state).contains(H2Error.Code.STREAM_CLOSED),
            state.failure.exists(_.h2Scope.contains(ErrorScope.Stream)),
          )
        },
      ),
      suite("abort, EOF and GOAWAY")(
        test("a peer RST_STREAM closes quietly and sends no echo") {
          val (state, out) =
            run(List(In.H2Headers(endStream = false, declaredLength = Long.MinValue), In.Data(2), In.Abort))
          assertTrue(
            state.phase == Phase.Closed,
            state.failure.isEmpty,
            out == List(Out.Deliver(2)),
          )
        },
        test("EOF mid-body closes quietly") {
          val (state, _) =
            run(List(In.H2Headers(endStream = false, declaredLength = Long.MinValue), In.Data(2), In.Eof))
          assertTrue(state.phase == Phase.Closed, state.failure.isEmpty)
        },
        test("GOAWAY covering this stream keeps it draining until EOF") {
          val machine  = new H2StreamMachine(open)
          val headers  =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val draining = machine.onFrame(headers, In.GoAway(1))
          val closed   = machine.onFrame(draining.state, In.Eof)
          assertTrue(
            draining.state.phase == Phase.Open,
            draining.state.draining,
            draining.out.isEmpty,
            closed.state.phase == Phase.Closed,
          )
        },
        test("GOAWAY below this stream id refuses it with REFUSED_STREAM") {
          val machine = new H2StreamMachine(open)
          val headers =
            machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
          val result  = machine.onFrame(headers, In.GoAway(0))
          assertTrue(
            result.state.phase == Phase.Failed,
            code(result.state).contains(H2Error.Code.REFUSED_STREAM),
            result.out == List(Out.CloseConnection),
          )
        },
        test("close is idempotent: every event after abort is absorbed") {
          val machine = new H2StreamMachine(open)
          val closed  = machine.onFrame(machine.initial, In.Abort).state
          val results = List[In](
            In.H2Headers(endStream = false, declaredLength = Long.MinValue),
            In.Data(1, endStream = true),
            In.H2Trailers(endStream = true),
            In.WindowUpdate(1),
            In.GoAway(0),
            In.Abort,
            In.Eof,
          ).map(event => machine.onFrame(closed, event))
          assertTrue(
            machine.isClosed(closed),
            results.forall(result => result.state == closed && result.out.isEmpty),
          )
        },
      ),
      suite("event guards")(
        test("H1 framing events are protocol errors on an H2 stream") {
          val machine = new H2StreamMachine(open)
          val result  = machine.onFrame(machine.initial, In.ChunkSize(1))
          assertTrue(
            result.state.phase == Phase.Failed,
            code(result.state).contains(H2Error.Code.PROTOCOL_ERROR),
          )
        },
        test("DATA before HEADERS is a protocol error") {
          val (state, _) = run(List(In.Data(1)))
          assertTrue(code(state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
        test("a stream WINDOW_UPDATE before HEADERS is a protocol error") {
          val (state, _) = run(List(In.WindowUpdate(1)))
          assertTrue(code(state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
        test("duplicate HEADERS is a protocol error") {
          val (state, _) =
            run(
              List(
                In.H2Headers(endStream = false, declaredLength = Long.MinValue),
                In.H2Headers(endStream = true, declaredLength = Long.MinValue),
              ),
            )
          assertTrue(code(state).contains(H2Error.Code.PROTOCOL_ERROR))
        },
      ),
    )
}
