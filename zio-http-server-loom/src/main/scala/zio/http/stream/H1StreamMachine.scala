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

import zio.http.h1.{H1BodyFraming, H1Error, H1Framing, H1Header, H1Headers, H1Limits}

/**
 * The H1 degenerate mapping of [[StreamMachine]].
 *
 * One implicit stream per connection. The head resolves framing exactly as
 * `H1Decoder` does; body events carry de-framed bytes. All H1 errors are
 * `H1Error` values, so the adapter keeps today's terminal status mapping (400
 * malformed, 413 oversize, 417 unsupported `Expect`) and always closes.
 *
 * `maxBodyBytes` is the driver's body cap (`Connector.maxRequestBodySize` for
 * the Loom transport); it is a policy bound on top of the codec's retention
 * bound in [[H1Limits]] and defaults to unlimited, so the machine is unchanged
 * for callers that only pass limits.
 */
private[http] final class H1StreamMachine(
  private[stream] val limits: H1Limits = H1Limits.Default,
  private[stream] val maxBodyBytes: Long = Long.MaxValue,
) extends StreamMachine[H1State, In, Out] {

  private val MaxDemand = 65536

  def initial: H1State = H1State.initial

  def onFrame(state: H1State, frame: In): Transition[H1State, Out] =
    if (state.closed) Transition(state, Nil)
    else
      frame match {
        case In.H1Head(method, headers)      => onHead(state, method, headers)
        case In.Data(bytes, _)               => onData(state, bytes)
        case In.ChunkSize(size)              => onChunkSize(state, size)
        case In.ChunkEnd                     => onChunkEnd(state)
        case In.End                          => onEnd(state)
        case In.EndWithTrailers(trailers, n) => onTrailers(state, trailers, n)
        case In.Abort | In.Eof               => Transition(state.copy(phase = Phase.Closed), List(Out.CloseConnection))
        case In.H2Headers(_, _)    => fail(state, H1Error.InvalidMessage("unexpected HEADERS frame for HTTP/1.1"))
        case In.H2Trailers(_)      => fail(state, H1Error.InvalidMessage("unexpected trailers frame for HTTP/1.1"))
        case In.WindowUpdate(_, _) => fail(state, H1Error.InvalidMessage("unexpected WINDOW_UPDATE for HTTP/1.1"))
        case In.GoAway(_)          => fail(state, H1Error.InvalidMessage("unexpected GOAWAY for HTTP/1.1"))
      }

  def onLocalEnd(state: H1State): Transition[H1State, Out] =
    if (state.closed) Transition(state, Nil)
    else Transition(state.copy(phase = Phase.Closed), Nil)

  /**
   * Inbound body demand the H1 driver reads by: remaining fixed length, current
   * chunk remaining, or the 64 KiB default while waiting for a chunk-size line;
   * `0` after the terminal chunk or when closed. The transport bounds each
   * socket read and streaming slice by this value (its read buffer, retention
   * room and route allowance still apply).
   */
  def demand(state: H1State): Int =
    if (state.closed) 0
    else
      state.framing match {
        case H1BodyFraming.Empty    => 0
        case H1BodyFraming.Fixed(_) => clamp(state.remaining)
        case H1BodyFraming.Chunked  =>
          if (state.sawTerminalChunk) 0
          else if (state.inChunk) clamp(state.chunkRemaining)
          else MaxDemand
      }

  // --------------------------------------------------------------- head

  private def onHead(state: H1State, method: String, headers: H1Headers): Transition[H1State, Out] =
    if (state.phase != Phase.Idle) fail(state, H1Error.InvalidMessage("duplicate request head"))
    else
      H1Framing.resolve(headers, limits, isResponse = false, statusCode = 0, requestMethod = method) match {
        case Left(error)    => fail(state, error)
        case Right(framing) =>
          validateExpect(headers) match {
            case Left(error)      =>
              fail(state, error)
            case Right(expect100) =>
              val announced = announcedTrailerNames(headers)
              val base      =
                state.copy(
                  method = method,
                  framing = framing,
                  announcedTrailers = announced,
                  expectContinue = expect100,
                )
              framing match {
                case H1BodyFraming.Empty         =>
                  Transition(base.copy(phase = Phase.HalfClosedRemote), List(Out.EndStream))
                case H1BodyFraming.Fixed(0L)     =>
                  Transition(base.copy(phase = Phase.HalfClosedRemote), List(Out.EndStream))
                case H1BodyFraming.Fixed(length) =>
                  if (length > maxBodyBytes)
                    fail(state, H1Error.BodyTooLarge("Content-Length " + length + " exceeds maxRequestBodySize"))
                  else {
                    val out = if (expect100) List(Out.Continue100) else Nil
                    Transition(base.copy(phase = Phase.Open, remaining = length), out)
                  }
                case H1BodyFraming.Chunked       =>
                  val out = if (expect100) List(Out.Continue100) else Nil
                  Transition(base.copy(phase = Phase.Open), out)
              }
          }
      }

  // --------------------------------------------------------------- body

  private def onData(state: H1State, bytes: Int): Transition[H1State, Out] =
    if (bytes < 0) fail(state, H1Error.InvalidMessage("negative body length"))
    else if (bytes == 0) Transition(state, Nil)
    else
      state.framing match {
        case H1BodyFraming.Fixed(_) if state.phase == Phase.Open                 =>
          if (bytes.toLong > state.remaining)
            fail(state, H1Error.InvalidMessage("body exceeds the declared Content-Length"))
          else {
            val accepted =
              state.copy(remaining = state.remaining - bytes.toLong, bodyBytes = state.bodyBytes + bytes.toLong)
            if (accepted.remaining == 0L)
              Transition(accepted.copy(phase = Phase.HalfClosedRemote), deliver(bytes) :+ Out.EndStream)
            else Transition(accepted, deliver(bytes))
          }
        case H1BodyFraming.Chunked if state.phase == Phase.Open && state.inChunk =>
          if (bytes.toLong > state.chunkRemaining)
            fail(state, H1Error.InvalidMessage("chunk data length exceeds the chunk-size line"))
          else if (exceedsRetention(state.bodyBytes, bytes.toLong))
            fail(state, H1Error.BodyTooLarge("chunked body exceeds the retention bound"))
          else if (exceedsBodyCap(state.bodyBytes, bytes.toLong))
            fail(state, H1Error.BodyTooLarge("chunked body exceeds maxRequestBodySize"))
          else {
            val remaining = state.chunkRemaining - bytes.toLong
            val accepted  =
              state.copy(
                chunkRemaining = remaining,
                inChunk = remaining > 0L,
                bodyBytes = state.bodyBytes + bytes.toLong,
              )
            Transition(accepted, deliver(bytes))
          }
        case _                                                                   =>
          fail(state, H1Error.InvalidMessage("unexpected body data"))
      }

  private def onChunkSize(state: H1State, size: Long): Transition[H1State, Out] =
    if (state.framing != H1BodyFraming.Chunked || state.phase != Phase.Open || state.inChunk)
      fail(state, H1Error.InvalidMessage("unexpected chunk-size line"))
    else if (state.sawTerminalChunk)
      fail(state, H1Error.InvalidMessage("chunk-size line after the terminal chunk"))
    else if (size < 0L)
      fail(state, H1Error.InvalidMessage("negative chunk size"))
    else if (size > limits.maxUndecodedBytes.toLong)
      fail(state, H1Error.BodyTooLarge("chunk size exceeds the retention bound"))
    else if (exceedsRetention(state.bodyBytes, size))
      fail(state, H1Error.BodyTooLarge("chunked body exceeds the retention bound"))
    else if (exceedsBodyCap(state.bodyBytes, size))
      fail(state, H1Error.BodyTooLarge("chunked body exceeds maxRequestBodySize"))
    else if (size == 0L)
      Transition(state.copy(sawTerminalChunk = true), Nil)
    else
      Transition(
        state.copy(
          inChunk = true,
          chunkRemaining = size,
          chunksStarted = state.chunksStarted + 1,
        ),
        Nil,
      )

  private def onChunkEnd(state: H1State): Transition[H1State, Out] =
    if (state.framing != H1BodyFraming.Chunked || state.phase != Phase.Open)
      fail(state, H1Error.InvalidMessage("unexpected chunk terminator"))
    else if (state.inChunk)
      fail(state, H1Error.InvalidMessage("chunk data truncated"))
    else if (state.chunksStarted == 0)
      fail(state, H1Error.InvalidMessage("chunk terminator without a chunk"))
    else if (state.sawTerminalChunk)
      fail(state, H1Error.InvalidMessage("chunk terminator after the terminal chunk"))
    else Transition(state, Nil)

  private def onEnd(state: H1State): Transition[H1State, Out] =
    state.framing match {
      case H1BodyFraming.Empty    => Transition(state.copy(phase = Phase.HalfClosedRemote), Nil)
      case H1BodyFraming.Fixed(_) =>
        if (state.remaining > 0L)
          fail(state, H1Error.InvalidMessage("body shorter than the declared Content-Length"))
        else Transition(state.copy(phase = Phase.HalfClosedRemote), List(Out.EndStream))
      case H1BodyFraming.Chunked  =>
        if (!state.sawTerminalChunk)
          fail(state, H1Error.InvalidMessage("chunked body ended without a terminal chunk"))
        else Transition(state.copy(phase = Phase.HalfClosedRemote), List(Out.EndStream))
    }

  private def onTrailers(
    state: H1State,
    trailers: List[H1Header],
    sectionBytes: Int,
  ): Transition[H1State, Out] =
    if (state.framing != H1BodyFraming.Chunked || !state.sawTerminalChunk)
      fail(state, H1Error.AmbiguousFraming("trailers require a chunked terminal chunk"))
    else if (sectionBytes > limits.maxTrailerSectionBytes)
      fail(state, H1Error.TrailerSectionTooLarge("trailer section exceeds the bound"))
    else if (trailers.length > limits.maxTrailerCount)
      fail(state, H1Error.TooManyTrailers("too many trailer fields"))
    else
      validateTrailers(state, trailers) match {
        case Left(error)      => fail(state, error)
        case Right(validated) =>
          val out = if (validated.isEmpty) List(Out.EndStream) else List(Out.Trailers(validated), Out.EndStream)
          Transition(state.copy(phase = Phase.HalfClosedRemote), out)
      }

  private def validateTrailers(state: H1State, trailers: List[H1Header]): Either[H1Error, List[H1Header]] = {
    var failure: Option[H1Error] = None
    val iterator                 = trailers.iterator
    while (iterator.hasNext && failure.isEmpty) {
      val trailer = iterator.next()
      if (trailer.name.equalsIgnoreCase("Content-Length") || trailer.name.equalsIgnoreCase("Transfer-Encoding"))
        failure = Some(H1Error.AmbiguousFraming("framing header inside trailers: '" + trailer.name + "'"))
      else if (trailer.name.length > limits.maxHeaderNameLength)
        failure = Some(H1Error.HeaderNameTooLong("trailer name exceeds the bound: '" + trailer.name + "'"))
      else if (trailer.value.length > limits.maxHeaderValueLength)
        failure = Some(H1Error.HeaderValueTooLong("trailer value exceeds the bound"))
      else if (!state.announcedTrailers.contains(trailer.name.toLowerCase))
        failure = Some(H1Error.AmbiguousFraming("unannounced trailer field: '" + trailer.name + "'"))
      else ()
    }
    failure match {
      case Some(error) => Left(error)
      case None        => Right(trailers)
    }
  }

  // --------------------------------------------------------------- helpers

  private def fail(state: H1State, error: H1Error): Transition[H1State, Out] = {
    val failure = StreamError.H1(error)
    Transition(
      state.copy(phase = Phase.Failed, failure = Some(failure)),
      List(Out.Respond(failure.h1Status), Out.CloseConnection),
    )
  }

  private def deliver(bytes: Int): List[Out] =
    if (bytes == 0) Nil else List(Out.Deliver(bytes))

  private def exceedsRetention(seen: Long, more: Long): Boolean =
    more > limits.maxUndecodedBytes.toLong || seen > limits.maxUndecodedBytes.toLong - more

  private def exceedsBodyCap(seen: Long, more: Long): Boolean =
    more > maxBodyBytes || seen > maxBodyBytes - more

  private def clamp(value: Long): Int =
    if (value <= 0L) 0 else if (value > MaxDemand.toLong) MaxDemand else value.toInt

  private def validateExpect(headers: H1Headers): Either[H1Error, Boolean] = {
    val expect = headers.firstHeaderValue("Expect")
    if (expect == null) Right(false)
    else if (headers.headerValueCount("Expect") != 1) Left(H1Error.UnsupportedExpectation("multiple Expect headers"))
    else if (trimOws(expect).equalsIgnoreCase("100-continue")) Right(true)
    else Left(H1Error.UnsupportedExpectation("unsupported Expect value: '" + expect + "'"))
  }

  private def announcedTrailerNames(headers: H1Headers): Set[String] = {
    val values = headers.headerValues("Trailer")
    val names  = Set.newBuilder[String]
    var i      = 0
    while (i < values.length) {
      val parts = values(i).split(",")
      var j     = 0
      while (j < parts.length) {
        val token = trimOws(parts(j)).toLowerCase
        if (token.nonEmpty) names += token
        j += 1
      }
      i += 1
    }
    names.result()
  }

  private def trimOws(value: String): String = {
    var from = 0
    var to   = value.length
    while (from < to && (value.charAt(from) == ' ' || value.charAt(from) == '\t')) from += 1
    while (to > from && (value.charAt(to - 1) == ' ' || value.charAt(to - 1) == '\t')) to -= 1
    if (from == 0 && to == value.length) value else value.substring(from, to)
  }
}
