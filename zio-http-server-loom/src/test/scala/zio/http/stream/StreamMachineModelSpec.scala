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

import zio.http.h1.{H1Header, H1Headers}
import zio.http.h2.H2Error

/**
 * Total-function and terminal-state properties shared by both machines.
 *
 * Every representative state is crossed with every protocol event; a missing
 * match arm would either throw `MatchError` or leave a transition undefined,
 * and the table assertion fails. Additional properties pin determinism,
 * idempotent close, and split-invariance of body delivery.
 */
object StreamMachineModelSpec extends ZIOSpecDefault {

  private def headers(pairs: (String, String)*): H1Headers =
    H1Headers(pairs.map { case (name, value) => H1Header(name, value) }.toList)

  private val h1Headers = headers("Host" -> "x", "Content-Length" -> "5")
  private val h1Chunked = headers("Host" -> "x", "Transfer-Encoding" -> "chunked")

  private val allEvents: List[In] =
    List(
      In.H1Head("POST", h1Headers),
      In.H2Headers(endStream = false, declaredLength = Long.MinValue),
      In.Data(1),
      In.Data(1, endStream = true),
      In.ChunkSize(1),
      In.ChunkEnd,
      In.End,
      In.EndWithTrailers(Nil, 0),
      In.H2Trailers(endStream = true),
      In.Abort,
      In.Eof,
      In.WindowUpdate(1),
      In.WindowUpdate(1, connectionLevel = true),
      In.GoAway(0),
    )

  private def h1Transition(machine: H1StreamMachine, state: H1State, event: In): H1State =
    machine.onFrame(state, event).state

  private def h1Reachable: List[H1State] = {
    val machine = new H1StreamMachine()
    List(
      machine.initial,
      h1Transition(machine, machine.initial, In.H1Head("POST", h1Headers)),
      h1Transition(machine, machine.initial, In.H1Head("POST", h1Chunked)),
      h1Transition(machine, machine.initial, In.H1Head("GET", headers("Host" -> "x"))),
      h1Transition(machine, machine.initial, In.Abort),
      h1Transition(
        machine,
        machine.initial,
        In.H1Head("POST", headers("Host" -> "x", "Content-Length" -> "2000000")),
      ),
    )
  }

  private def h2Reachable: List[H2State] = {
    val machine = new H2StreamMachine(H2StreamConfig(streamId = 1))
    val opened = machine.onFrame(machine.initial, In.H2Headers(endStream = false, declaredLength = Long.MinValue)).state
    val remoteEnd =
      machine.onFrame(machine.initial, In.H2Headers(endStream = true, declaredLength = Long.MinValue)).state
    val localEnd  = machine.onLocalEnd(opened).state
    List(
      machine.initial,
      opened,
      remoteEnd,
      localEnd,
      machine.onFrame(machine.initial, In.Abort).state,
      machine.onFrame(machine.initial, In.WindowUpdate(0)).state,
    )
  }

  private def checkTotalH1: List[String] = {
    val machine  = new H1StreamMachine()
    val failures = List.newBuilder[String]
    h1Reachable.foreach { state =>
      allEvents.foreach { event =>
        val first = machine.onFrame(state, event)
        if (first == null) failures += s"null transition: $state / $event"
        else {
          if (first.state == null) failures += s"null state: $state / $event"
          if (first.out == null) failures += s"null output: $state / $event"
          if (first != machine.onFrame(state, event)) failures += s"non-deterministic: $state / $event"
          if (state.closed && (first.state != state || first.out.nonEmpty))
            failures += s"closed state not absorbing: $state / $event -> $first"
          if (first.state.failure.isDefined && first.state.phase != Phase.Failed)
            failures += s"failure without Failed phase: $state / $event -> ${first.state}"
          if (first.state.phase == Phase.Failed && first.state.failure.isEmpty)
            failures += s"Failed phase without failure value: $state / $event -> ${first.state}"
          if (machine.demand(first.state) < 0) failures += s"negative demand: $state / $event"
          if (first.state.closed && machine.demand(first.state) != 0)
            failures += s"closed state still demands: $state / $event"
          if (machine.isClosed(first.state) != first.state.closed)
            failures += s"isClosed disagrees with state: $state / $event"
        }
      }
    }
    failures.result()
  }

  private def checkTotalH2: List[String] = {
    val machine  = new H2StreamMachine(H2StreamConfig(streamId = 1))
    val failures = List.newBuilder[String]
    h2Reachable.foreach { state =>
      allEvents.foreach { event =>
        val first = machine.onFrame(state, event)
        if (first == null) failures += s"null transition: $state / $event"
        else {
          if (first.state == null) failures += s"null state: $state / $event"
          if (first.out == null) failures += s"null output: $state / $event"
          if (first != machine.onFrame(state, event)) failures += s"non-deterministic: $state / $event"
          if (state.closed && (first.state != state || first.out.nonEmpty))
            failures += s"closed state not absorbing: $state / $event -> $first"
          if (first.state.failure.isDefined && first.state.phase != Phase.Failed)
            failures += s"failure without Failed phase: $state / $event -> ${first.state}"
          if (first.state.phase == Phase.Failed && first.state.failure.isEmpty)
            failures += s"Failed phase without failure value: $state / $event -> ${first.state}"
          if (machine.demand(first.state) < 0) failures += s"negative demand: $state / $event"
          if (first.state.closed && machine.demand(first.state) != 0)
            failures += s"closed state still demands: $state / $event"
          if (machine.sendDemand(first.state) < 0) failures += s"negative sendDemand: $state / $event"
          if (machine.isClosed(first.state) != first.state.closed)
            failures += s"isClosed disagrees with state: $state / $event"
        }
      }
    }
    failures.result()
  }

  private def split(total: Int, parts: Int): List[Int] =
    if (total <= 0 || parts <= 0) Nil
    else {
      val builder = List.newBuilder[Int]
      val base    = total / parts
      var rest    = total
      var index   = 0
      while (index < parts && rest > 0) {
        val size = math.min(if (index == parts - 1) rest else base, rest)
        if (size > 0) {
          builder += size
          rest -= size
        }
        index += 1
      }
      if (rest > 0) builder += rest
      builder.result()
    }

  private def runH1(machine: H1StreamMachine, events: List[In]): H1State =
    events.foldLeft(machine.initial)((state, event) => machine.onFrame(state, event).state)

  private def runH2(machine: H2StreamMachine, events: List[In]): H2State =
    events.foldLeft(machine.initial)((state, event) => machine.onFrame(state, event).state)

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("StreamMachineModelSpec")(
      test("every reachable H1 (state, event) pair is defined and terminal-safe") {
        val failures = checkTotalH1
        assertTrue(h1Reachable.size * allEvents.size >= 84, failures.isEmpty)
      },
      test("every reachable H2 (state, event) pair is defined and terminal-safe") {
        val failures = checkTotalH2
        assertTrue(h2Reachable.size * allEvents.size >= 84, failures.isEmpty)
      },
      test("every In constructor is exercised by the event table") {
        val described = allEvents.map(_.getClass.getSimpleName).toSet
        assertTrue(
          described.contains("H1Head"),
          described.contains("H2Headers"),
          described.contains("Data"),
          described.contains("ChunkSize"),
          described.contains("ChunkEnd$"),
          described.contains("End$"),
          described.contains("EndWithTrailers"),
          described.contains("H2Trailers"),
          described.contains("Abort$"),
          described.contains("Eof$"),
          described.contains("WindowUpdate"),
          described.contains("GoAway"),
        )
      },
      test("any split of a fixed body reaches the same terminal state") {
        val machine = new H1StreamMachine()
        check(Gen.int(0, 200)) { total =>
          val head     = In.H1Head("POST", headers("Host" -> "x", "Content-Length" -> total.toString))
          val whole    = runH1(machine, head :: (if (total == 0) Nil else List(In.Data(total))))
          val splitEvs = head :: split(total, 3).map(size => In.Data(size): In)
          val splitRun = runH1(machine, splitEvs)
          assertTrue(
            whole.phase == splitRun.phase,
            whole.bodyBytes == splitRun.bodyBytes,
            whole.failure == splitRun.failure,
          )
        }
      },
      test("any split of an H2 body reaches the same terminal state") {
        val machine = new H2StreamMachine(H2StreamConfig(streamId = 1))
        check(Gen.int(0, 200)) { total =>
          val head     = In.H2Headers(endStream = total == 0, declaredLength = total.toLong)
          val whole    =
            runH2(machine, List(head) ++ (if (total == 0) Nil else List(In.Data(total, endStream = true))))
          val splitEvs =
            if (total == 0) List(head)
            else {
              val parts = split(total, 3)
              List(head) ++ parts.zipWithIndex.map { case (size, index) =>
                In.Data(size, endStream = index == parts.length - 1): In
              }
            }
          val splitRun = runH2(machine, splitEvs)
          assertTrue(
            whole.phase == splitRun.phase,
            whole.bodyBytes == splitRun.bodyBytes,
            whole.failure == splitRun.failure,
          )
        }
      },
      test("terminal failure values are H2 codes only for the H2 machine") {
        val h1       = new H1StreamMachine()
        val h2       = new H2StreamMachine(H2StreamConfig(streamId = 1))
        val h1Failed =
          h1.onFrame(h1.initial, In.H1Head("POST", headers("Host" -> "x", "Content-Length" -> "2000000"))).state
        val h2Failed = h2.onFrame(h2.initial, In.WindowUpdate(0)).state
        assertTrue(
          h1Failed.failure.exists(_.h2Code.isEmpty),
          h1Failed.failure.exists(_.h1Error.isDefined),
          h2Failed.failure.exists(_.h1Error.isEmpty),
          h2Failed.failure.exists(_.h2Code.contains(H2Error.Code.PROTOCOL_ERROR)),
        )
      },
    )
}
