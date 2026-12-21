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
 * One request-body scan event emitted by [[H1Decoder]] at an existing scan
 * point.
 *
 * Events carry only what the decoder has already de-framed; they never carry
 * raw wire bytes. The decoder keeps its linear byte scan, header/line grammar,
 * CRLF checks and bounds - a sink decides framing legality, body caps, trailer
 * validation and the message lifecycle from these events.
 *
 * Exactly one event maps to one `zio.http.stream.In` value in the server-side
 * adapter (`H1MachineSink`), which is what lets the pure `H1StreamMachine`
 * become the authority without the codec depending on the server.
 */
private[h1] sealed trait H1BodyEvent extends Product with Serializable

private[h1] object H1BodyEvent {

  /**
   * The request head completed: request line plus header section are parsed and
   * the `Host` grammar is validated. The framing has not been resolved yet -
   * the sink's [[H1BodyDecision.HeadAccepted]] verdict supplies it, so the
   * framing rules live in the sink (the machine), not in the decoder.
   */
  final case class Head(method: String, headers: H1Headers) extends H1BodyEvent

  /** A parsed chunk-size line; `0` opens the trailer section. */
  final case class ChunkSize(size: Long) extends H1BodyEvent

  /**
   * De-framed body bytes are available: the whole fixed-length body in one
   * event (the decoder slices exact ranges) or one chunk payload.
   */
  final case class Data(bytes: Int) extends H1BodyEvent

  /** The CRLF terminating a chunk payload has been verified. */
  case object ChunkEnd extends H1BodyEvent

  /** The terminal chunk completed and the whole trailer section was parsed. */
  final case class EndWithTrailers(trailers: List[H1Header], sectionBytes: Int) extends H1BodyEvent

  /**
   * A fixed-length body is complete without a [[Data]] event. Emitted by
   * drivers that finish a zero-length fixed body explicitly; the decoder
   * reports zero-length completion as `Data(0)` instead.
   */
  case object End extends H1BodyEvent

  /**
   * The decoder is poisoning this connection with `error`. The message is dead;
   * the sink may record the terminal state, but the decoder never resumes it.
   */
  final case class Abort(error: H1Error) extends H1BodyEvent
}

/**
 * A synchronous verdict for one [[H1BodyEvent]].
 *
 * Decisions are computed inline, so the decoder stays a single-pass loop with
 * no continuation, future or callback re-entry. Exactly one decision answers
 * one event: `Deliver`/`Trailers` fold the trailing end-of-message verdict into
 * their `last` flag, so no answer needs to be an ordered list.
 */
private[h1] sealed trait H1BodyDecision extends Product with Serializable

private[h1] object H1BodyDecision {

  /** Accepted: keep scanning, no other effect. */
  case object Continue extends H1BodyDecision

  /**
   * The head verdict: `framing` is the resolved body framing and
   * `expectContinue` says a legal `100-continue` expectation was present.
   */
  final case class HeadAccepted(framing: H1BodyFraming, expectContinue: Boolean) extends H1BodyDecision

  /**
   * Deliver `bytes` body bytes to the application; `last` completes the remote
   * half.
   */
  final case class Deliver(bytes: Int, last: Boolean) extends H1BodyDecision

  /** Deliver request trailer fields; `last` completes the remote half. */
  final case class Trailers(trailers: List[H1Header], last: Boolean) extends H1BodyDecision

  /** The message's remote half is complete. */
  case object End extends H1BodyDecision

  /** Fatal: poison the connection with `error`. */
  final case class Fail(error: H1Error) extends H1BodyDecision
}

/**
 * The body-framing decision seam between [[H1Decoder]]'s byte scanner and a
 * framing policy.
 *
 * The codec ships [[H1BodySink.assembling]], which reproduces the decoder's
 * historical strict rules byte for byte. The Loom server installs an
 * `H1MachineSink` that answers from the pure `H1StreamMachine`, so the machine
 *   - not the assembler - decides framing legality, caps, trailers and poison.
 */
private[h1] trait H1BodySink {

  /**
   * Feeds one scan event and returns its single decision. Must be total and
   * pure: no I/O, no exceptions, no blocking.
   */
  def onEvent(event: H1BodyEvent): H1BodyDecision

  /**
   * Inbound body bytes the sink wants next, or `Int.MaxValue` when the sink
   * does not impose a body-demand bound. A machine-backed sink returns
   * `H1StreamMachine.demand`; the decoder uses it to bound a streaming slice
   * and the transport uses it to size socket reads.
   */
  def demand: Int = Int.MaxValue
}

private[h1] object H1BodySink {

  /** The default strict sink: today's decoder rules, unchanged. */
  def assembling(limits: H1Limits): H1BodySink = new Assembling(limits)

  /**
   * The pre-streaming framing policy, moved out of the decoder without a
   * semantic change: `H1Framing.resolve` for the head, `Expect` validation,
   * chunk-size caps, and trailer section/field validation.
   */
  private[h1] final class Assembling(limits: H1Limits) extends H1BodySink {
    private var framing: H1BodyFraming         = H1BodyFraming.Empty
    private var bodyBytes: Long                = 0L
    private var sawTerminalChunk: Boolean      = false
    private var announcedTrailers: Set[String] = Set.empty[String]
    private var expectContinue: Boolean        = false

    def onEvent(event: H1BodyEvent): H1BodyDecision =
      event match {
        case H1BodyEvent.Head(method, headers)          => onHead(method, headers)
        case H1BodyEvent.ChunkSize(size)                => onChunkSize(size)
        case H1BodyEvent.Data(bytes)                    => onData(bytes)
        case H1BodyEvent.ChunkEnd                       => H1BodyDecision.Continue
        case H1BodyEvent.EndWithTrailers(trailers, len) => onTrailers(trailers, len)
        case H1BodyEvent.End                            => onEnd()
        case H1BodyEvent.Abort(_)                       => H1BodyDecision.Continue
      }

    private def onHead(method: String, headers: H1Headers): H1BodyDecision = {
      framing = H1BodyFraming.Empty
      bodyBytes = 0L
      sawTerminalChunk = false
      expectContinue = false
      announcedTrailers = announcedTrailerNames(headers)
      H1Framing.resolve(headers, limits, isResponse = false, statusCode = 0, requestMethod = method) match {
        case Left(error)     => fail(error)
        case Right(resolved) =>
          val expectError = validateExpect(headers)
          if (expectError != null) fail(expectError)
          else {
            framing = resolved
            H1BodyDecision.HeadAccepted(resolved, expectContinue)
          }
      }
    }

    private def onChunkSize(size: Long): H1BodyDecision =
      if (framing != H1BodyFraming.Chunked) fail(H1Error.InvalidMessage("unexpected chunk-size line"))
      else if (sawTerminalChunk) fail(H1Error.InvalidMessage("chunk-size line after the terminal chunk"))
      else if (size < 0L) fail(H1Error.InvalidMessage("negative chunk size"))
      else if (size > limits.maxUndecodedBytes.toLong)
        fail(H1Error.BodyTooLarge("chunk size exceeds the retention bound"))
      else if (exceedsRetention(bodyBytes, size))
        fail(H1Error.BodyTooLarge("chunked body exceeds the retention bound"))
      else {
        if (size == 0L) sawTerminalChunk = true
        H1BodyDecision.Continue
      }

    private def onData(bytes: Int): H1BodyDecision =
      if (bytes < 0) fail(H1Error.InvalidMessage("negative body length"))
      else
        framing match {
          case H1BodyFraming.Fixed(length) =>
            if (bodyBytes + bytes.toLong > length)
              fail(H1Error.InvalidMessage("body exceeds the declared Content-Length"))
            else {
              bodyBytes += bytes.toLong
              H1BodyDecision.Deliver(bytes, last = bodyBytes == length)
            }
          case H1BodyFraming.Chunked       =>
            if (exceedsRetention(bodyBytes, bytes.toLong))
              fail(H1Error.BodyTooLarge("chunked body exceeds the retention bound"))
            else {
              bodyBytes += bytes.toLong
              H1BodyDecision.Deliver(bytes, last = false)
            }
          case H1BodyFraming.Empty         => H1BodyDecision.Continue
        }

    private def onEnd(): H1BodyDecision =
      framing match {
        case H1BodyFraming.Fixed(length) if bodyBytes < length =>
          fail(H1Error.InvalidMessage("body shorter than the declared Content-Length"))
        case H1BodyFraming.Chunked if !sawTerminalChunk        =>
          fail(H1Error.InvalidMessage("chunked body ended without a terminal chunk"))
        case _                                                 => H1BodyDecision.End
      }

    private def onTrailers(trailers: List[H1Header], sectionBytes: Int): H1BodyDecision =
      if (framing != H1BodyFraming.Chunked || !sawTerminalChunk)
        fail(H1Error.AmbiguousFraming("trailers require a chunked terminal chunk"))
      else if (sectionBytes > limits.maxTrailerSectionBytes)
        fail(H1Error.TrailerSectionTooLarge("trailer section exceeds the bound"))
      else if (trailers.length > limits.maxTrailerCount)
        fail(H1Error.TooManyTrailers("too many trailer fields"))
      else {
        val invalid = validateTrailers(trailers)
        if (invalid != null) fail(invalid)
        else if (trailers.isEmpty) H1BodyDecision.End
        else H1BodyDecision.Trailers(trailers, last = true)
      }

    private def validateTrailers(trailers: List[H1Header]): H1Error | Null = {
      val iterator                = trailers.iterator
      var failure: H1Error | Null = null
      while (iterator.hasNext && failure == null) {
        val trailer = iterator.next()
        if (trailer.name.equalsIgnoreCase("Content-Length") || trailer.name.equalsIgnoreCase("Transfer-Encoding"))
          failure = H1Error.AmbiguousFraming("framing header inside trailers: '" + trailer.name + "'")
        else if (trailer.name.length > limits.maxHeaderNameLength)
          failure = H1Error.HeaderNameTooLong("trailer name exceeds the bound: '" + trailer.name + "'")
        else if (trailer.value.length > limits.maxHeaderValueLength)
          failure = H1Error.HeaderValueTooLong("trailer value exceeds the bound")
        else if (!announcedTrailers.contains(trailer.name.toLowerCase))
          failure = H1Error.AmbiguousFraming("unannounced trailer field: '" + trailer.name + "'")
        else ()
      }
      failure
    }

    private def fail(error: H1Error): H1BodyDecision = H1BodyDecision.Fail(error)

    private def exceedsRetention(seen: Long, more: Long): Boolean =
      more > limits.maxUndecodedBytes.toLong || seen > limits.maxUndecodedBytes.toLong - more

    private def validateExpect(headers: H1Headers): H1Error | Null = {
      val expect = headers.firstHeaderValue("Expect")
      if (expect == null) null
      else if (headers.headerValueCount("Expect") != 1) H1Error.UnsupportedExpectation("multiple Expect headers")
      else if (H1Validation.equalsIgnoreCase(H1Validation.trimOWS(expect), "100-continue")) {
        expectContinue = true
        null
      } else H1Error.UnsupportedExpectation("unsupported Expect value: '" + expect + "'")
    }

    private def announcedTrailerNames(headers: H1Headers): Set[String] = {
      val values = headers.headerValues("Trailer")
      val names  = Set.newBuilder[String]
      var i      = 0
      while (i < values.length) {
        val parts = values(i).split(",")
        var j     = 0
        while (j < parts.length) {
          val token = H1Validation.trimOWS(parts(j)).toLowerCase
          if (token.nonEmpty) names += token
          j += 1
        }
        i += 1
      }
      names.result()
    }
  }
}
