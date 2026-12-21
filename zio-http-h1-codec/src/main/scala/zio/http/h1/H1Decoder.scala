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

import scala.collection.mutable.ArrayBuffer
import scala.collection.mutable.ListBuffer

import zio.blocks.chunk.Chunk

/**
 * HTTP/1.1 decoder with resumable, linear-time request and response parsers.
 *
 * Both scans persist their state across feeds: a cursor is the first buffer
 * index not yet proven LF-free, and a per-message state machine (start/status
 * line, header section, fixed body, chunk framing, trailer section) remembers
 * what has already been parsed. Each buffered byte is therefore examined O(1)
 * times no matter how the socket delivers it, and every line bound is enforced
 * during the scan - an unterminated line past its bound is rejected before any
 * CRLF arrives.
 *
 * The two paths share the byte buffer, the poison flag, the monotonic scan
 * counter, and compaction, but keep separate cursors and state machines. Both
 * maintain the invariant that `start` is 0 on every feed entry, so [[poisoned]]
 * and [[bufferedBytes]] stay coherent for either path. A single instance must
 * not be interleaved between the two paths.
 */
final class H1Decoder(
  val limits: H1Limits = H1Limits.Default,
  onHead: H1Head => BodyPolicy = _ => BodyPolicy.Buffer,
) {

  /**
   * The framing policy for request bodies. The default reproduces the strict
   * pre-streaming rules; the Loom server installs a sink backed by the pure
   * `H1StreamMachine`, which then owns legality, caps and trailer validation.
   *
   * Kept out of the constructor so the public signature never mentions the
   * `private[h1]` [[H1BodySink]] SPI; install it with [[withBodySink]].
   */
  private[h1] var bodySink: H1BodySink = H1BodySink.assembling(limits)

  /**
   * Installs `sink` as the body framing policy; returns `this` for chaining.
   */
  private[h1] def withBodySink(sink: H1BodySink): H1Decoder = {
    bodySink = sink
    this
  }

  private val CR: Byte = 13
  private val LF: Byte = 10

  private var buffer: Array[Byte]   = new Array[Byte](8192)
  private var start: Int            = 0
  private var end: Int              = 0
  private var poisonedFlag: Boolean = false
  private var compactionCount: Long = 0L

  /**
   * Opt-in request-transition ring. Shared allocation-free instance unless
   * `-Dzio.http.fsm.trace=true`; see [[H1Trace]].
   */
  private var traceRef: H1Trace = H1Trace.forConnection()

  private[h1] def this(limits: H1Limits, onHead: H1Head => BodyPolicy, trace: H1Trace) = {
    this(limits, onHead)
    this.traceRef = trace
  }

  /** Transition ring of the request path (empty when tracing is disabled). */
  private[h1] def trace: H1Trace = traceRef

  // ---------------------------------------------------- resumable request scan

  /** Which part of the message starting at `start` is being accumulated. */
  private var reqState: H1Decoder.RequestState = H1Decoder.ReqLine

  /** Start of the line currently being scanned. */
  private var lineStart: Int = 0

  /** First buffer index not yet proven LF-free; the LF scan resumes here. */
  private var scanFrom: Int = 0

  /** Monotonic count of buffer bytes examined by the active scanner. */
  private var scannedBytesCount: Long = 0L

  /**
   * Step outcomes that carry no error are `case object`s, so a productive state
   * step allocates nothing; only [[H1Decoder.Step.Fail]] is constructed, and
   * only on a poisoned connection.
   */
  private val Continue: H1Decoder.Step = H1Decoder.Step.Continue
  private val Blocked: H1Decoder.Step  = H1Decoder.Step.Blocked

  /**
   * Scratch result of the last successful [[parseHeaderFieldRange]] call: name
   * and value ranges as absolute buffer positions with the value OWS-trimmed.
   * Written instead of returning a 4-tuple, which would allocate once per
   * field.
   */
  private var fieldNameOffset: Int  = 0
  private var fieldNameLength: Int  = 0
  private var fieldValueOffset: Int = 0
  private var fieldValueLength: Int = 0

  /** Per-message accumulators, cleared by [[resetMessage]] after every emit. */
  private var method: String            = null
  private var target: String            = null
  private val headerBlockBuilder        = new H1HeaderBlock.Builder
  private var headersStart              = 0
  private var headerCount               = 0
  private var headerSectionBytes        = 0
  private var currentHeaders: H1Headers = H1Headers.Empty
  private var framing: H1BodyFraming    = H1BodyFraming.Empty
  private var bodyLength: Long          = 0L
  private var bodyStart: Int            = 0
  private var chunkRemaining: Long      = 0L
  private var dataStart: Int            = 0
  private val bodyBuffer                = ArrayBuffer.empty[Byte]
  private val trailerFields             = ListBuffer.empty[H1Header]
  private var trailerSectionBytes       = 0

  /**
   * When set for the current message, body bytes are counted and validated but
   * never copied: the emitted [[H1Request]] carries an empty body. Set by the
   * head policy (see [[H1Decoder.onHead]]); reset with the message.
   */
  private var discardBody: Boolean = false

  // ------------------------------------------------------- streamed request body
  //
  // A `BodyPolicy.Stream` head is not emitted as a request: the driver hands the
  // handler a pull cursor and the body bytes are delivered one chunk at a time
  // by [[pullBody]]. The same framing checks and the same [[H1BodySink]] events
  // run as on the buffered path; only the retention differs (one chunk, never
  // the whole body).

  /** A Stream head completed and is waiting for the driver to dispatch it. */
  private var streamHeadPending: Boolean = false

  /** The current message's body is being pulled incrementally. */
  private var streamBodyActive: Boolean = false

  /** The next chunk produced by a streaming step, if any. */
  private var streamChunk: Chunk[Byte] = null

  /** The current message's streamed body reached its framing terminator. */
  private var streamEnded: Boolean = false

  /** Fatal body error recorded while streaming; replayed on every pull. */
  private var streamFailure: H1Error = null

  /** Bytes of the current message's streamed body handed to the driver. */
  private var streamBodyBytes: Long = 0L

  /** Scratch emission sink for streaming steps (which never emit a request). */
  private val streamOnlyMessages = ListBuffer.empty[H1Request]

  // --------------------------------------------------- resumable response scan

  /** Which part of the response starting at `start` is being accumulated. */
  private var respState: H1Decoder.ResponseState = H1Decoder.RespStatusLine

  /** Start of the response line currently being scanned. */
  private var respLineStart: Int = 0

  /** First buffer index of the response line not yet proven LF-free. */
  private var respScanFrom: Int = 0

  /** Status line and header section of the response being parsed. */
  private var respStatus: Int                    = 0
  private var respReason: String                 = null
  private val respHeaderBlockBuilder             = new H1HeaderBlock.Builder
  private var respHeadersStart: Int              = 0
  private var respHeaderCount: Int               = 0
  private var respHeaderSectionBytes: Int        = 0
  private var respHeaders: H1Headers             = H1Headers.Empty
  private var respFraming: H1BodyFraming         = H1BodyFraming.Empty
  private var respBodyLength: Long               = 0L
  private var respBodyStart: Int                 = 0
  private var respBodySeenBytes: Long            = 0L
  private var respChunkRemaining: Long           = 0L
  private var respDataStart: Int                 = 0
  private val respBodyBuffer                     = ArrayBuffer.empty[Byte]
  private val respTrailerFields                  = ListBuffer.empty[H1Header]
  private var respTrailerCount: Int              = 0
  private var respTrailerSectionBytes: Int       = 0
  private var respAnnouncedTrailers: Set[String] = Set.empty[String]

  def poisoned: Boolean   = poisonedFlag
  def bufferedBytes: Int  = end - start
  def bufferCapacity: Int = buffer.length
  def compactions: Long   = compactionCount

  /**
   * Body bytes the installed sink wants next (the machine's demand contract).
   */
  private[h1] def bodyDemand: Int = bodySink.demand

  /**
   * Monotonic count of buffer bytes examined by the active scanner. A decoder
   * instance is driven on one path only, so this is the request or the response
   * scan count depending on which entry point is used.
   */
  private[h1] def scannedBytes: Long = scannedBytesCount

  def feed(bytes: Chunk[Byte]): Either[H1Error, List[H1Request]] = {
    if (poisonedFlag) Left(H1Error.DecoderPoisoned())
    else {
      append(bytes)
      drainRequests()
    }
  }

  /**
   * Array-slice entry point for socket reads: appends `bytes[offset, offset +
   * length)` directly, so a caller can feed a reused read buffer without the
   * `Arrays.copyOf` + `Chunk.fromArray` pair [[feed]] needs. Shares the request
   * state machine and error behaviour with [[feed]].
   */
  def feed(bytes: Array[Byte], offset: Int, length: Int): Either[H1Error, List[H1Request]] = {
    if (poisonedFlag) Left(H1Error.DecoderPoisoned())
    else {
      append(bytes, offset, length)
      drainRequests()
    }
  }

  private def drainRequests(): Either[H1Error, List[H1Request]] = {
    val messages         = ListBuffer.empty[H1Request]
    var failure: H1Error = null
    var running          = true
    while (running && (failure eq null)) {
      val step: H1Decoder.Step = reqState match {
        case H1Decoder.ReqLine      => stepReqLine()
        case H1Decoder.Headers      => stepHeaders()
        case H1Decoder.AfterHeaders => stepAfterHeaders(messages)
        case H1Decoder.BodyFixed    => stepBodyFixed(messages, Long.MaxValue)
        case H1Decoder.ChunkSize    => stepChunkSize()
        case H1Decoder.ChunkData    => stepChunkData(Long.MaxValue)
        case H1Decoder.ChunkTrailer => stepChunkTrailer(messages)
      }
      step match {
        case H1Decoder.Step.Fail(error) => failure = error
        case H1Decoder.Step.Blocked     => running = false
        case H1Decoder.Step.Continue    => ()
      }
    }
    if (failure ne null) {
      trace.record(reqState.id, H1Trace.Event.Error, lineStart)
      poison(failure)
    } else {
      compactRequestBuffer()
      if (end - start > limits.maxUndecodedBytes) {
        trace.record(reqState.id, H1Trace.Event.Error, lineStart)
        poison(H1Error.RetentionOverflow())
      } else Right(messages.toList)
    }
  }

  def feedResponse(bytes: Chunk[Byte], requestMethod: String): Either[H1Error, List[H1Response]] = {
    if (poisonedFlag) Left(H1Error.DecoderPoisoned())
    else {
      append(bytes)
      drainResponses(requestMethod)
    }
  }

  private def drainResponses(requestMethod: String): Either[H1Error, List[H1Response]] = {
    val messages         = ListBuffer.empty[H1Response]
    var failure: H1Error = null
    var running          = true
    while (running && (failure eq null)) {
      val step: H1Decoder.Step = respState match {
        case H1Decoder.RespStatusLine   => stepRespStatusLine()
        case H1Decoder.RespHeaders      => stepRespHeaders()
        case H1Decoder.RespAfterHeaders => stepRespAfterHeaders(requestMethod, messages)
        case H1Decoder.RespBodyFixed    => stepRespBodyFixed(messages)
        case H1Decoder.RespChunkSize    => stepRespChunkSize()
        case H1Decoder.RespChunkData    => stepRespChunkData()
        case H1Decoder.RespTrailers     => stepRespTrailers(messages)
      }
      step match {
        case H1Decoder.Step.Fail(error) => failure = error
        case H1Decoder.Step.Blocked     => running = false
        case H1Decoder.Step.Continue    => ()
      }
    }
    if (failure ne null) poison(failure)
    else {
      compactResponseBuffer()
      if (end - start > limits.maxUndecodedBytes) poison(H1Error.RetentionOverflow())
      else Right(messages.toList)
    }
  }

  // ------------------------------------------------------------------- states

  private def stepReqLine(): H1Decoder.Step =
    scanLine(
      scanFrom,
      lineStart,
      limits.maxRequestLineLength,
      H1Error.LineTooLong("request line exceeds the bound"),
    ) match {
      case H1Decoder.LineBlocked(resume)                       =>
        scanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        parseRequestLine(latin1(contentStart, contentEnd)) match {
          case error: H1Error =>
            H1Decoder.Step.Fail(error)
          case null           =>
            headersStart = next
            lineStart = next
            scanFrom = next
            reqState = H1Decoder.Headers
            trace.record(H1Trace.State.Headers, H1Trace.Event.ReqLine, next)
            Continue
        }
    }

  private def stepHeaders(): H1Decoder.Step = {
    val bound = limits.maxHeaderSectionBytes - headerSectionBytes - 2
    scanLine(scanFrom, lineStart, bound, H1Error.HeaderSectionTooLarge("header section exceeds the bound")) match {
      case H1Decoder.LineBlocked(resume)                       =>
        scanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        if (contentStart == contentEnd) {
          currentHeaders = H1Headers.fromBlock(headerBlockBuilder.result(buffer, headersStart, contentStart))
          lineStart = next
          scanFrom = next
          reqState = H1Decoder.AfterHeaders
          trace.record(H1Trace.State.AfterHeaders, H1Trace.Event.Headers, next)
          Continue
        } else
          parseHeaderFieldRange(contentStart, contentEnd) match {
            case error: H1Error =>
              H1Decoder.Step.Fail(error)
            case null           =>
              val nameOffset  = fieldNameOffset
              val nameLength  = fieldNameLength
              val valueOffset = fieldValueOffset
              val valueLength = fieldValueLength
              headerSectionBytes += (contentEnd - contentStart) + 2
              headerCount += 1
              if (nameLength > limits.maxHeaderNameLength)
                H1Decoder.Step.Fail(
                  H1Error.HeaderNameTooLong(
                    "header name exceeds the bound: '" + latin1(nameOffset, nameOffset + nameLength) + "'",
                  ),
                )
              else if (valueLength > limits.maxHeaderValueLength)
                H1Decoder.Step.Fail(H1Error.HeaderValueTooLong("header value exceeds the bound"))
              else if (headerSectionBytes > limits.maxHeaderSectionBytes)
                H1Decoder.Step.Fail(H1Error.HeaderSectionTooLarge("header section exceeds the bound"))
              else if (headerCount > limits.maxHeaderCount)
                H1Decoder.Step.Fail(H1Error.TooManyHeaders("too many header fields"))
              else {
                headerBlockBuilder.add(nameOffset, nameLength, valueOffset, valueLength)
                lineStart = next
                scanFrom = next
                Continue
              }
          }
    }
  }

  private def stepAfterHeaders(messages: ListBuffer[H1Request]): H1Decoder.Step =
    validateRequestHost(target, currentHeaders) match {
      case error: H1Error => H1Decoder.Step.Fail(error)
      case null           =>
        // The head event hands framing resolution to the sink: it decides the
        // framing (and rejects ambiguous framing / an illegal Expect) with the
        // same rules the pure machine applies.
        bodySink.onEvent(H1BodyEvent.Head(method, currentHeaders)) match {
          case H1BodyDecision.Fail(error)                            => H1Decoder.Step.Fail(error)
          case H1BodyDecision.HeadAccepted(resolved, expectContinue) =>
            framing = resolved
            val policy = onHead(H1Head(method, target, currentHeaders, resolved, expectContinue))
            discardBody = policy == BodyPolicy.Discard
            if (policy == BodyPolicy.Stream && hasStreamableBody(resolved)) {
              beginStreamingMessage(resolved)
              Blocked
            } else
              resolved match {
                case H1BodyFraming.Empty         =>
                  emitRequest(messages, lineStart, emptyChunk, H1Headers.Empty)
                  Continue
                case H1BodyFraming.Fixed(length) =>
                  bodyLength = length
                  bodyStart = lineStart
                  reqState = H1Decoder.BodyFixed
                  trace.record(H1Trace.State.BodyFixed, H1Trace.Event.Body, lineStart)
                  Continue
                case H1BodyFraming.Chunked       =>
                  bodyBuffer.clear()
                  reqState = H1Decoder.ChunkSize
                  trace.record(H1Trace.State.ChunkSize, H1Trace.Event.Body, lineStart)
                  Continue
              }
          case _                                                     =>
            H1Decoder.Step.Fail(H1Error.InvalidMessage("body sink did not resolve the request framing"))
        }
    }

  /**
   * Caps a streaming slice to the sink's demand contract. A non-positive demand
   * is treated as unbounded here so the default assembling sink (which does not
   * participate in demand gating) keeps its historical slices.
   */
  private def demandBounded(size: Long): Long = {
    val demand = bodySink.demand
    if (demand > 0 && demand.toLong < size) demand.toLong else size
  }

  /**
   * One fixed body state for both retention modes: buffered/discard waits for
   * the full declared length and emits one request; streamed slices emit
   * partial chunks as they arrive and end at the declared length.
   */
  private def stepBodyFixed(messages: ListBuffer[H1Request], maxBytesRemaining: Long): H1Decoder.Step =
    if (streamBodyActive) {
      val available = end - bodyStart
      if (available <= 0) Blocked
      else {
        val remaining = bodyLength - streamBodyBytes
        val size      = demandBounded(math.min(remaining, available.toLong)).toInt
        if (size.toLong > maxBytesRemaining)
          H1Decoder.Step.Fail(H1Error.BodyTooLarge("streamed body exceeds the effective body limit"))
        else
          bodySink.onEvent(H1BodyEvent.Data(size)) match {
            case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
            case _                          =>
              streamChunk = copyChunk(bodyStart, size)
              streamBodyBytes += size
              scannedBytesCount += size.toLong
              bodyStart += size
              start = bodyStart
              lineStart = bodyStart
              scanFrom = bodyStart
              if (streamBodyBytes == bodyLength) finishStreamingBody()
              Continue
          }
      }
    } else {
      val available = (end - bodyStart).toLong
      if (available < bodyLength) Blocked
      else {
        val length = bodyLength.toInt
        bodySink.onEvent(H1BodyEvent.Data(length)) match {
          case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
          case _                          =>
            val body = if (discardBody) emptyChunk else copyChunk(bodyStart, length)
            scannedBytesCount += length.toLong
            emitRequest(messages, bodyStart + length, body, H1Headers.Empty)
            Continue
        }
      }
    }

  private def stepChunkSize(): H1Decoder.Step =
    scanLine(
      scanFrom,
      lineStart,
      limits.maxChunkLineLength,
      H1Error.LineTooLong("chunk-size line exceeds the bound"),
    ) match {
      case H1Decoder.LineBlocked(resume)                       =>
        scanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        if (contentStart == contentEnd) H1Decoder.Step.Fail(H1Error.InvalidMessage("empty chunk-size line"))
        else if (contentEnd - contentStart > limits.maxChunkLineLength)
          H1Decoder.Step.Fail(H1Error.LineTooLong("chunk-size line exceeds the bound"))
        else {
          val raw  = latin1(contentStart, contentEnd)
          val size = H1Validation.parseChunkSize(raw)
          if (size < 0L) H1Decoder.Step.Fail(H1Error.InvalidMessage("invalid chunk size: '" + raw + "'"))
          // The sink owns the chunk caps (per-chunk and cumulative); the route
          // limit is enforced by the driver's cursor before a chunk is handed
          // to the handler.
          else
            bodySink.onEvent(H1BodyEvent.ChunkSize(size)) match {
              case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
              case _                          =>
                if (size == 0L) {
                  lineStart = next
                  scanFrom = next
                  reqState = H1Decoder.ChunkTrailer
                  trace.record(H1Trace.State.ChunkTrailer, H1Trace.Event.Chunk, next)
                  Continue
                } else {
                  chunkRemaining = size
                  dataStart = next
                  lineStart = next
                  scanFrom = next
                  reqState = H1Decoder.ChunkData
                  trace.record(H1Trace.State.ChunkData, H1Trace.Event.Chunk, next)
                  Continue
                }
            }
        }
    }

  /**
   * One chunk-data state for both retention modes. Buffered/discard waits for
   * the complete chunk plus CRLF and emits the chunk once; streamed slices emit
   * partial payloads as bytes arrive and verify the CRLF after the last payload
   * byte. Both emit `Data` before `ChunkEnd` in stream order.
   */
  private def stepChunkData(maxBytesRemaining: Long): H1Decoder.Step =
    if (streamBodyActive) {
      if (chunkRemaining > 0L) {
        val available = end - dataStart
        if (available <= 0) Blocked
        else {
          val size = demandBounded(math.min(chunkRemaining, available.toLong)).toInt
          if (size.toLong > maxBytesRemaining)
            H1Decoder.Step.Fail(H1Error.BodyTooLarge("chunked body exceeds the effective body limit"))
          else
            bodySink.onEvent(H1BodyEvent.Data(size)) match {
              case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
              case _                          =>
                streamChunk = copyChunk(dataStart, size)
                streamBodyBytes += size
                scannedBytesCount += size.toLong
                chunkRemaining -= size
                dataStart += size
                start = dataStart
                lineStart = dataStart
                scanFrom = dataStart
                Continue
            }
        }
      } else if ((end - dataStart) < 2) Blocked
      else if (buffer(dataStart) != CR || buffer(dataStart + 1) != LF)
        H1Decoder.Step.Fail(H1Error.InvalidMessage("chunk data terminator must be CRLF"))
      else
        bodySink.onEvent(H1BodyEvent.ChunkEnd) match {
          case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
          case _                          =>
            scannedBytesCount += 2L
            val next = dataStart + 2
            lineStart = next
            scanFrom = next
            start = next
            dataStart = next
            reqState = H1Decoder.ChunkSize
            trace.record(H1Trace.State.ChunkSize, H1Trace.Event.Chunk, next)
            Continue
        }
    } else {
      val needed = chunkRemaining + 2L
      if ((end - dataStart).toLong < needed) Blocked
      else {
        val dataEnd = dataStart + chunkRemaining.toInt
        if (buffer(dataEnd) != CR || buffer(dataEnd + 1) != LF)
          H1Decoder.Step.Fail(H1Error.InvalidMessage("chunk data terminator must be CRLF"))
        else {
          bodySink.onEvent(H1BodyEvent.Data(chunkRemaining.toInt)) match {
            case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
            case _                          =>
              bodySink.onEvent(H1BodyEvent.ChunkEnd) match {
                case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
                case _                          =>
                  if (!discardBody) {
                    var i = dataStart
                    while (i < dataEnd) {
                      bodyBuffer += buffer(i)
                      i += 1
                    }
                  }
                  scannedBytesCount += chunkRemaining + 2L
                  lineStart = dataEnd + 2
                  scanFrom = dataEnd + 2
                  reqState = H1Decoder.ChunkSize
                  trace.record(H1Trace.State.ChunkSize, H1Trace.Event.Chunk, dataEnd + 2)
                  Continue
              }
          }
        }
      }
    }

  /**
   * Trailer section for both retention modes: fields are validated by the sink.
   * Buffered requests emit the collected trailers with the request; streamed
   * bodies drop them (the handler contract has no trailer view) and finish the
   * streaming message.
   */
  private def stepChunkTrailer(messages: ListBuffer[H1Request]): H1Decoder.Step = {
    val bound = limits.maxTrailerSectionBytes - trailerSectionBytes - 2
    scanLine(scanFrom, lineStart, bound, H1Error.TrailerSectionTooLarge("trailer section exceeds the bound")) match {
      case H1Decoder.LineBlocked(resume)                       =>
        scanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        if (contentStart == contentEnd) {
          val parsed = trailerFields.toList
          bodySink.onEvent(H1BodyEvent.EndWithTrailers(parsed, trailerSectionBytes)) match {
            case H1BodyDecision.Fail(error) => H1Decoder.Step.Fail(error)
            case decision                   =>
              if (streamBodyActive) {
                start = next
                lineStart = next
                scanFrom = next
                finishStreamingBody()
                Continue
              } else {
                val trailers = decision match {
                  case H1BodyDecision.Trailers(fields, _) => H1Headers(fields)
                  case _                                  => H1Headers.Empty
                }
                emitRequest(
                  messages,
                  next,
                  if (discardBody) emptyChunk else Chunk.fromArray(bodyBuffer.toArray),
                  trailers,
                )
                Continue
              }
          }
        } else
          parseHeaderField(latin1(contentStart, contentEnd)) match {
            case Left(error)  => H1Decoder.Step.Fail(error)
            case Right(field) =>
              trailerSectionBytes += (contentEnd - contentStart) + 2
              trailerFields += field
              lineStart = next
              scanFrom = next
              Continue
          }
    }
  }

  // -------------------------------------------------- streamed request bodies

  /**
   * Consumes the pending `Stream` head marker. Called by the driver exactly
   * once per streamed request, right before it dispatches the handler.
   */
  private[h1] def takeStreamingHead(): Boolean =
    if (streamHeadPending) {
      streamHeadPending = false
      true
    } else false

  /**
   * Pulls the next streamed body chunk. One call advances the existing request
   * state machine until it either produces a body chunk, reaches the framing
   * terminator, or runs out of buffered bytes (`NeedMore`). The caller supplies
   * more bytes with [[feedStreamingBody]] and pulls again.
   *
   * The chunk is the de-framed payload: an exact fixed-length slice, or one
   * complete chunk payload (the CRLF terminator was already verified). The
   * sink's verification and byte accounting run exactly as on the buffered
   * path.
   */
  private[h1] def pullBody(): H1Decoder.BodyPull = pullBody(Long.MaxValue)

  /**
   * Streaming pull bounded by the remaining body budget: a slice that would
   * cross the effective limit fails before it is copied or emitted.
   */
  private[h1] def pullBody(maxBytesRemaining: Long): H1Decoder.BodyPull = {
    if (streamFailure != null) return H1Decoder.BodyPull.Failed(streamFailure)
    if (streamEnded) return H1Decoder.BodyPull.End
    if (streamChunk != null) {
      val chunk = streamChunk
      streamChunk = null
      return H1Decoder.BodyPull.Data(chunk)
    }
    var result: H1Decoder.BodyPull = null
    while (result == null) {
      val step: H1Decoder.Step =
        reqState match {
          case H1Decoder.BodyFixed    => stepBodyFixed(streamOnlyMessages, maxBytesRemaining)
          case H1Decoder.ChunkSize    => stepChunkSize()
          case H1Decoder.ChunkData    => stepChunkData(maxBytesRemaining)
          case H1Decoder.ChunkTrailer => stepChunkTrailer(streamOnlyMessages)
          case _ => H1Decoder.Step.Fail(H1Error.InvalidMessage("no streamed request body is active"))
        }
      step match {
        case H1Decoder.Step.Fail(error) =>
          streamFailure = error
          streamEnded = true
          streamBodyActive = false
          poison(error)
          result = H1Decoder.BodyPull.Failed(error)
        case H1Decoder.Step.Continue    =>
          if (streamChunk != null) {
            val chunk = streamChunk
            streamChunk = null
            result = H1Decoder.BodyPull.Data(chunk)
          } else if (streamEnded || !streamBodyActive) result = H1Decoder.BodyPull.End
        case H1Decoder.Step.Blocked     =>
          if (streamChunk != null) {
            val chunk = streamChunk
            streamChunk = null
            result = H1Decoder.BodyPull.Data(chunk)
          } else if (streamEnded || !streamBodyActive) result = H1Decoder.BodyPull.End
          else result = H1Decoder.BodyPull.NeedMore
      }
    }
    result
  }

  /**
   * Appends bytes read from the socket to the streamed body's buffer. Nothing
   * is parsed here; [[pullBody]] drives the state machine. Consumed bytes are
   * compacted away first, so the retained window is the unconsumed tail, not
   * the body size.
   */
  private[h1] def feedStreamingBody(bytes: Array[Byte], offset: Int, length: Int): Either[H1Error, Unit] =
    if (poisonedFlag) Left(H1Error.DecoderPoisoned())
    else {
      compactRequestBuffer()
      append(bytes, offset, length)
      if (end - start > limits.maxUndecodedBytes) {
        val error = H1Error.RetentionOverflow()
        streamFailure = error
        streamEnded = true
        streamBodyActive = false
        poison(error)
        Left(error)
      } else Right(())
    }

  private def hasStreamableBody(framing: H1BodyFraming): Boolean =
    framing match {
      case H1BodyFraming.Empty     => false
      case H1BodyFraming.Fixed(0L) => false
      case H1BodyFraming.Fixed(_)  => true
      case H1BodyFraming.Chunked   => true
    }

  /**
   * Arms the current message for incremental pulls instead of request emission.
   * `start` moves past the head so compaction can drop it, while every cursor
   * (`lineStart`, `scanFrom`, `bodyStart`) keeps pointing at the first body
   * byte.
   */
  private def beginStreamingMessage(framing: H1BodyFraming): Unit = {
    streamHeadPending = true
    streamBodyActive = true
    streamChunk = null
    streamEnded = false
    streamFailure = null
    streamBodyBytes = 0L
    start = lineStart
    bodyStart = lineStart
    framing match {
      case H1BodyFraming.Fixed(length) =>
        bodyLength = length
        reqState = H1Decoder.BodyFixed
        trace.record(H1Trace.State.BodyFixed, H1Trace.Event.Body, lineStart)
      case H1BodyFraming.Chunked       =>
        bodyBuffer.clear()
        trailerFields.clear()
        trailerSectionBytes = 0
        reqState = H1Decoder.ChunkSize
        trace.record(H1Trace.State.ChunkSize, H1Trace.Event.Body, lineStart)
      case _                           => ()
    }
  }

  /**
   * Ends the current streamed message: the next pull reports `End` and the
   * normal request state machine is ready for the next message on the
   * connection.
   */
  private def finishStreamingBody(): Unit = {
    streamEnded = true
    streamBodyActive = false
    start = math.max(start, lineStart)
    resetMessage()
    // Streaming leaves `start` at the end of the consumed body, possibly with
    // bufferedBytes == 0; compact here so the next append (a keep-alive request
    // read directly into a non-empty tail) still sees start == 0.
    compactRequestBuffer()
  }

  // ---------------------------------------------------------- response states

  private def stepRespStatusLine(): H1Decoder.Step =
    scanLine(
      respScanFrom,
      respLineStart,
      limits.maxStatusLineLength,
      H1Error.LineTooLong("status line exceeds the bound"),
    ) match {
      case H1Decoder.LineBlocked(resume)                       =>
        respScanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        parseStatusLine(latin1(contentStart, contentEnd)) match {
          case error: H1Error =>
            H1Decoder.Step.Fail(error)
          case null           =>
            respHeadersStart = next
            respLineStart = next
            respScanFrom = next
            respState = H1Decoder.RespHeaders
            Continue
        }
    }

  private def stepRespHeaders(): H1Decoder.Step = {
    val bound = limits.maxHeaderSectionBytes - respHeaderSectionBytes - 2
    scanLine(
      respScanFrom,
      respLineStart,
      bound,
      H1Error.HeaderSectionTooLarge("header section exceeds the bound"),
    ) match {
      case H1Decoder.LineBlocked(resume)                       =>
        respScanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        if (contentStart == contentEnd) {
          respHeaders = H1Headers.fromBlock(respHeaderBlockBuilder.result(buffer, respHeadersStart, contentStart))
          respLineStart = next
          respScanFrom = next
          respState = H1Decoder.RespAfterHeaders
          Continue
        } else
          parseHeaderFieldRange(contentStart, contentEnd) match {
            case error: H1Error =>
              H1Decoder.Step.Fail(error)
            case null           =>
              val nameOffset  = fieldNameOffset
              val nameLength  = fieldNameLength
              val valueOffset = fieldValueOffset
              val valueLength = fieldValueLength
              respHeaderSectionBytes += (contentEnd - contentStart) + 2
              respHeaderCount += 1
              if (nameLength > limits.maxHeaderNameLength)
                H1Decoder.Step.Fail(
                  H1Error.HeaderNameTooLong(
                    "header name exceeds the bound: '" + latin1(nameOffset, nameOffset + nameLength) + "'",
                  ),
                )
              else if (valueLength > limits.maxHeaderValueLength)
                H1Decoder.Step.Fail(H1Error.HeaderValueTooLong("header value exceeds the bound"))
              else if (respHeaderSectionBytes > limits.maxHeaderSectionBytes)
                H1Decoder.Step.Fail(H1Error.HeaderSectionTooLarge("header section exceeds the bound"))
              else if (respHeaderCount > limits.maxHeaderCount)
                H1Decoder.Step.Fail(H1Error.TooManyHeaders("too many header fields"))
              else {
                respHeaderBlockBuilder.add(nameOffset, nameLength, valueOffset, valueLength)
                respLineStart = next
                respScanFrom = next
                Continue
              }
          }
    }
  }

  private def stepRespAfterHeaders(
    requestMethod: String,
    messages: ListBuffer[H1Response],
  ): H1Decoder.Step = {
    val headersEnd = respLineStart
    if (isNoBody(respStatus, requestMethod)) {
      if (respHeaders.contains("Transfer-Encoding"))
        H1Decoder.Step.Fail(H1Error.AmbiguousFraming("Transfer-Encoding is forbidden on a bodyless response"))
      else {
        respFraming = H1BodyFraming.Empty
        emitResponse(messages, headersEnd, emptyChunk, H1Headers.Empty)
        Continue
      }
    } else
      H1Framing.resolve(
        respHeaders,
        limits,
        isResponse = true,
        statusCode = respStatus,
        requestMethod = requestMethod,
      ) match {
        case Left(error)    => H1Decoder.Step.Fail(error)
        case Right(framing) =>
          respFraming = framing
          framing match {
            case H1BodyFraming.Empty         =>
              emitResponse(messages, headersEnd, emptyChunk, H1Headers.Empty)
              Continue
            case H1BodyFraming.Fixed(length) =>
              respBodyLength = length
              respBodyStart = headersEnd
              respState = H1Decoder.RespBodyFixed
              Continue
            case H1BodyFraming.Chunked       =>
              respBodyBuffer.clear()
              respBodySeenBytes = 0L
              respAnnouncedTrailers = announcedTrailerNames(respHeaders)
              respState = H1Decoder.RespChunkSize
              Continue
          }
      }
  }

  private def stepRespBodyFixed(messages: ListBuffer[H1Response]): H1Decoder.Step = {
    val available = (end - respBodyStart).toLong
    if (available < respBodyLength) Blocked
    else {
      val length = respBodyLength.toInt
      val body   = copyChunk(respBodyStart, length)
      scannedBytesCount += respBodyLength
      emitResponse(messages, respBodyStart + length, body, H1Headers.Empty)
      Continue
    }
  }

  private def stepRespChunkSize(): H1Decoder.Step =
    scanLine(
      respScanFrom,
      respLineStart,
      limits.maxChunkLineLength,
      H1Error.LineTooLong("chunk-size line exceeds the bound"),
    ) match {
      case H1Decoder.LineBlocked(resume)                       =>
        respScanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        if (contentStart == contentEnd) H1Decoder.Step.Fail(H1Error.InvalidMessage("empty chunk-size line"))
        else if (contentEnd - contentStart > limits.maxChunkLineLength)
          H1Decoder.Step.Fail(H1Error.LineTooLong("chunk-size line exceeds the bound"))
        else {
          val raw  = latin1(contentStart, contentEnd)
          val size = H1Validation.parseChunkSize(raw)
          if (size < 0L) H1Decoder.Step.Fail(H1Error.InvalidMessage("invalid chunk size: '" + raw + "'"))
          else if (size > limits.maxUndecodedBytes.toLong)
            H1Decoder.Step.Fail(H1Error.BodyTooLarge("chunk size exceeds the retention bound"))
          else if (respBodySeenBytes + size > limits.maxUndecodedBytes.toLong)
            H1Decoder.Step.Fail(H1Error.BodyTooLarge("chunked body exceeds the retention bound"))
          else if (size == 0L) {
            respLineStart = next
            respScanFrom = next
            respState = H1Decoder.RespTrailers
            Continue
          } else {
            respChunkRemaining = size
            respDataStart = next
            respLineStart = next
            respScanFrom = next
            respState = H1Decoder.RespChunkData
            Continue
          }
        }
    }

  private def stepRespChunkData(): H1Decoder.Step = {
    val needed = respChunkRemaining + 2L
    if ((end - respDataStart).toLong < needed) Blocked
    else {
      val dataEnd = respDataStart + respChunkRemaining.toInt
      if (buffer(dataEnd) != CR || buffer(dataEnd + 1) != LF)
        H1Decoder.Step.Fail(H1Error.InvalidMessage("chunk data terminator must be CRLF"))
      else {
        var i = respDataStart
        while (i < dataEnd) {
          respBodyBuffer += buffer(i)
          i += 1
        }
        respBodySeenBytes += respChunkRemaining
        scannedBytesCount += respChunkRemaining + 2L
        respLineStart = dataEnd + 2
        respScanFrom = dataEnd + 2
        respState = H1Decoder.RespChunkSize
        Continue
      }
    }
  }

  private def stepRespTrailers(messages: ListBuffer[H1Response]): H1Decoder.Step = {
    val bound = limits.maxTrailerSectionBytes - respTrailerSectionBytes - 2
    scanLine(
      respScanFrom,
      respLineStart,
      bound,
      H1Error.TrailerSectionTooLarge("trailer section exceeds the bound"),
    ) match {
      case H1Decoder.LineBlocked(resume)                       =>
        respScanFrom = resume
        Blocked
      case H1Decoder.LineFailed(error)                         => H1Decoder.Step.Fail(error)
      case H1Decoder.LineFound(contentStart, contentEnd, next) =>
        if (contentStart == contentEnd) {
          val parsed      = respTrailerFields.toList
          val unannounced = parsed.find(header => !respAnnouncedTrailers.contains(header.name.toLowerCase))
          unannounced match {
            case Some(header) =>
              H1Decoder.Step.Fail(H1Error.AmbiguousFraming("unannounced trailer field: '" + header.name + "'"))
            case None         =>
              emitResponse(messages, next, Chunk.fromArray(respBodyBuffer.toArray), H1Headers(parsed))
              Continue
          }
        } else
          parseHeaderField(latin1(contentStart, contentEnd)) match {
            case Left(error)  => H1Decoder.Step.Fail(error)
            case Right(field) =>
              respTrailerSectionBytes += (contentEnd - contentStart) + 2
              respTrailerCount += 1
              if (field.name.equalsIgnoreCase("Content-Length") || field.name.equalsIgnoreCase("Transfer-Encoding"))
                H1Decoder.Step.Fail(H1Error.AmbiguousFraming("framing header inside trailers: '" + field.name + "'"))
              else if (field.name.length > limits.maxHeaderNameLength)
                H1Decoder.Step.Fail(H1Error.HeaderNameTooLong("trailer name exceeds the bound: '" + field.name + "'"))
              else if (field.value.length > limits.maxHeaderValueLength)
                H1Decoder.Step.Fail(H1Error.HeaderValueTooLong("trailer value exceeds the bound"))
              else if (respTrailerSectionBytes > limits.maxTrailerSectionBytes)
                H1Decoder.Step.Fail(H1Error.TrailerSectionTooLarge("trailer section exceeds the bound"))
              else if (respTrailerCount > limits.maxTrailerCount)
                H1Decoder.Step.Fail(H1Error.TooManyTrailers("too many trailer fields"))
              else {
                respTrailerFields += field
                respLineStart = next
                respScanFrom = next
                Continue
              }
          }
    }
  }

  // ------------------------------------------------------------------ helpers

  /**
   * Single-pass LF scan of the line starting at `lineFrom`, resuming at `from`.
   *
   * `from` is the first index not yet proven LF-free; `lineFrom` is where the
   * line's content begins. The scan is single-pass: a CR is resolved by peeking
   * the next byte (a CR at the buffer edge blocks and resumes on the CR
   * itself), so every buffered byte is examined O(1) times across feeds.
   * `bound` is the maximum content length this line may have; a regular byte
   * that proves the line would exceed it fails immediately with `boundError`,
   * before any LF arrives. An empty line never trips the bound, as it has no
   * content bytes.
   */
  private def scanLine(from: Int, lineFrom: Int, bound: Int, boundError: H1Error): H1Decoder.LineResult = {
    var i = from
    while (i < end) {
      scannedBytesCount += 1L
      val b = buffer(i)
      if (b == LF)
        // A legal line always completes on the CR peek below, so an LF
        // reached by the scan is bare or not CR-terminated.
        return H1Decoder.LineFailed(H1Error.InvalidMessage("line must end with CRLF"))
      if (b == CR) {
        if (i + 1 == end)
          return H1Decoder.LineBlocked(i)
        if (buffer(i + 1) != LF)
          return H1Decoder.LineFailed(H1Error.InvalidMessage("lone CR inside a line"))
        scannedBytesCount += 1L
        val contentLength = i - lineFrom
        scannedBytesCount += contentLength.toLong
        return H1Decoder.LineFound(lineFrom, i, i + 2)
      }
      if (i + 1 - lineFrom > bound)
        return H1Decoder.LineFailed(boundError)
      i += 1
    }
    H1Decoder.LineBlocked(end)
  }

  private def emitRequest(messages: ListBuffer[H1Request], next: Int, body: Chunk[Byte], trailers: H1Headers): Unit = {
    messages += H1Request(method, target, currentHeaders, body, framing, trailers)
    start = next
    resetMessage()
    trace.record(H1Trace.State.ReqLine, H1Trace.Event.Emit, next)
  }

  /**
   * Drops every per-message accumulator and points the scan at the next request
   * line. The consumed prefix is compacted away once per feed, after the parse
   * loop, together with the cursor shift.
   */
  private def resetMessage(): Unit = {
    reqState = H1Decoder.ReqLine
    lineStart = start
    scanFrom = start
    method = null
    target = null
    headerBlockBuilder.reset()
    headersStart = 0
    headerCount = 0
    headerSectionBytes = 0
    currentHeaders = H1Headers.Empty
    framing = H1BodyFraming.Empty
    bodyLength = 0L
    bodyStart = 0
    discardBody = false
    chunkRemaining = 0L
    dataStart = 0
    bodyBuffer.clear()
    trailerFields.clear()
    trailerSectionBytes = 0
  }

  private def emitResponse(
    messages: ListBuffer[H1Response],
    next: Int,
    body: Chunk[Byte],
    trailers: H1Headers,
  ): Unit = {
    messages += H1Response(respStatus, respReason, respHeaders, body, respFraming, trailers)
    start = next
    resetResponse()
  }

  /**
   * Drops every per-response accumulator and points the scan at the next status
   * line. Mirrors [[resetMessage]]; the consumed prefix is compacted once per
   * feed after the parse loop.
   */
  private def resetResponse(): Unit = {
    respState = H1Decoder.RespStatusLine
    respLineStart = start
    respScanFrom = start
    respStatus = 0
    respReason = null
    respHeaderBlockBuilder.reset()
    respHeadersStart = 0
    respHeaderCount = 0
    respHeaderSectionBytes = 0
    respHeaders = H1Headers.Empty
    respFraming = H1BodyFraming.Empty
    respBodyLength = 0L
    respBodyStart = 0
    respBodySeenBytes = 0L
    respChunkRemaining = 0L
    respDataStart = 0
    respBodyBuffer.clear()
    respTrailerFields.clear()
    respTrailerCount = 0
    respTrailerSectionBytes = 0
    respAnnouncedTrailers = Set.empty[String]
  }

  private def poison(error: H1Error): Either[H1Error, Nothing] = {
    // Tell the sink the message is dead before the decoder drops every
    // per-message accumulator: the framing policy can then record its terminal
    // state (the machine abort) without ever seeing the next message.
    bodySink.onEvent(H1BodyEvent.Abort(error))
    poisonedFlag = true
    start = 0
    end = 0
    resetMessage()
    resetResponse()
    Left(error)
  }

  /**
   * Compacts the consumed prefix once per feed and shifts the persisted scan
   * cursors with it, so `start` is 0 again on the next feed's entry.
   */
  private def compactRequestBuffer(): Unit =
    if (start > 0) {
      val remaining = end - start
      if (remaining > 0) System.arraycopy(buffer, start, buffer, 0, remaining)
      end = remaining
      lineStart -= start
      scanFrom -= start
      bodyStart -= start
      dataStart -= start
      headersStart -= start
      headerBlockBuilder.rebase(start)
      start = 0
      compactionCount += 1L
    }

  /** Compaction for the response path: identical shift discipline. */
  private def compactResponseBuffer(): Unit =
    if (start > 0) {
      val remaining = end - start
      if (remaining > 0) System.arraycopy(buffer, start, buffer, 0, remaining)
      end = remaining
      respLineStart -= start
      respScanFrom -= start
      respBodyStart -= start
      respDataStart -= start
      respHeadersStart -= start
      respHeaderBlockBuilder.rebase(start)
      start = 0
      compactionCount += 1L
    }

  private def append(bytes: Chunk[Byte]): Unit = {
    val length = bytes.length
    ensureAppendCapacity(length)
    if (length > 0) bytes.copyToArray(buffer, end, length)
    end += length
  }

  private def append(bytes: Array[Byte], offset: Int, length: Int): Unit = {
    ensureAppendCapacity(length)
    if (length > 0) System.arraycopy(bytes, offset, buffer, end, length)
    end += length
  }

  /**
   * Makes room for `length` more bytes after the live window. Both scanners
   * maintain `start == 0` on every append entry (feed compacts after each
   * drain; streaming feed compacts first), so the live window is always
   * `[0, end)` and growth copies it from index 0 without rebasing cursors.
   */
  private def ensureAppendCapacity(length: Int): Unit = {
    val needed = end + length
    if (needed > buffer.length) {
      if (start != 0)
        throw new IllegalStateException("H1Decoder buffer invariant violated: start=" + start)
      var capacity = buffer.length * 2
      while (capacity < needed) capacity *= 2
      val grown    = new Array[Byte](capacity)
      System.arraycopy(buffer, 0, grown, 0, end)
      buffer = grown
    }
  }

  /**
   * Every HTTP/1.1 request carries exactly one non-empty `Host`, regardless of
   * the request-target form; an absolute-form target must additionally agree
   * with it on host and port.
   */
  private def validateRequestHost(target: String, headers: H1Headers): H1Error | Null = {
    val host = headers.firstHeaderValue("Host")
    if (host == null) H1Error.InvalidMessage("HTTP/1.1 request requires a Host header")
    else if (headers.headerValueCount("Host") > 1) H1Error.InvalidMessage("multiple Host headers")
    else {
      val trimmed = H1Validation.trimOWS(host)
      if (trimmed.isEmpty) H1Error.InvalidMessage("empty Host header")
      else if (isAbsoluteForm(target)) checkAbsoluteFormHost(target, trimmed)
      else null
    }
  }

  private def isAbsoluteForm(target: String): Boolean =
    target.regionMatches(true, 0, "https://", 0, 8) || target.regionMatches(true, 0, "http://", 0, 7)

  private def checkAbsoluteFormHost(target: String, hostHeader: String): H1Error | Null = {
    val https              = target.regionMatches(true, 0, "https://", 0, 8)
    val schemeEnd          = if (https) 8 else 7
    var authorityEnd       = target.length
    var i                  = schemeEnd
    var found              = false
    while (i < target.length && !found) {
      val c = target.charAt(i)
      if (c == '/' || c == '?' || c == '#') {
        authorityEnd = i
        found = true
      } else i += 1
    }
    val authority          = target.substring(schemeEnd, authorityEnd)
    val (uriHost, uriPort) = splitAuthority(authority)
    val (hdrHost, hdrPort) = splitAuthority(hostHeader)
    if (!uriHost.equalsIgnoreCase(hdrHost))
      H1Error.InvalidMessage("Host header conflicts with the absolute-form target authority")
    else {
      val defaultPort = if (https) 443L else 80L
      (parsePort(uriPort), parsePort(hdrPort)) match {
        case (Right(uriPortValue), Right(hdrPortValue)) =>
          if (uriPortValue.getOrElse(defaultPort) == hdrPortValue.getOrElse(defaultPort)) null
          else H1Error.InvalidMessage("Host header port conflicts with the absolute-form target")
        case _                                          =>
          H1Error.InvalidMessage("malformed port in the Host header or the absolute-form target")
      }
    }
  }

  /**
   * Splits an authority into its host part and raw port; the port is None when
   * absent.
   */
  private def splitAuthority(authority: String): (String, Option[String]) =
    if (authority.startsWith("[")) {
      val close = authority.indexOf(']')
      if (close < 0) (authority, None)
      else if (authority.length > close + 1 && authority.charAt(close + 1) == ':')
        (authority.substring(0, close + 1), Some(authority.substring(close + 2)))
      else (authority.substring(0, close + 1), None)
    } else {
      val colon = authority.lastIndexOf(':')
      if (colon > 0) (authority.substring(0, colon), Some(authority.substring(colon + 1)))
      else (authority, None)
    }

  /**
   * Parses a raw port; Left when the port is present but is not a plain digit
   * run.
   */
  private def parsePort(raw: Option[String]): Either[Unit, Option[Long]] =
    raw match {
      case None        => Right(None)
      case Some(value) =>
        if (value.isEmpty) Left(())
        else {
          var i     = 0
          var acc   = 0L
          var valid = true
          while (i < value.length && valid) {
            val c = value.charAt(i)
            if (c < '0' || c > '9') valid = false
            else if (acc > (Long.MaxValue - (c - '0').toLong) / 10L) valid = false
            else acc = acc * 10L + (c - '0').toLong
            i += 1
          }
          if (valid) Right(Some(acc)) else Left(())
        }
    }

  /**
   * Lowercased field names announced by the Trailer header; empty when the
   * message announces none.
   */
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

  private def latin1(from: Int, until: Int): String = {
    val chars = new Array[Char](until - from)
    var i     = 0
    while (from + i < until) {
      chars(i) = (buffer(from + i) & 0xff).toChar
      i += 1
    }
    new String(chars)
  }

  private def parseRequestLine(content: String): H1Error | Null = {
    val first  = content.indexOf(' ')
    val second = if (first < 0) -1 else content.indexOf(' ', first + 1)
    if (first <= 0 || second <= first + 1 || second == content.length - 1 || content.indexOf(' ', second + 1) >= 0)
      H1Error.InvalidMessage("invalid request line: '" + content + "'")
    else {
      val parsedMethod = content.substring(0, first)
      val parsedTarget = content.substring(first + 1, second)
      val version      = content.substring(second + 1)
      if (content.length > limits.maxRequestLineLength) H1Error.LineTooLong("request line exceeds the bound")
      else if (!H1Validation.isToken(parsedMethod)) H1Error.InvalidMessage("invalid method: '" + parsedMethod + "'")
      else if (!H1Validation.isValidTarget(parsedTarget))
        H1Error.InvalidMessage("invalid target: '" + parsedTarget + "'")
      else if (version != "HTTP/1.1") H1Error.InvalidMessage("unsupported version: '" + version + "'")
      else {
        method = parsedMethod
        target = parsedTarget
        null
      }
    }
  }

  private def parseStatusLine(content: String): H1Error | Null = {
    if (content.length > limits.maxStatusLineLength) return H1Error.LineTooLong("status line exceeds the bound")
    if (!content.startsWith("HTTP/1.1 ") || content.length < 12)
      return H1Error.InvalidMessage("invalid status line: '" + content + "'")
    val digits = content.substring(9, 12)
    if (!isDigits(digits) || content.length < 13 || content.charAt(12) != ' ')
      return H1Error.InvalidMessage("invalid status line: '" + content + "'")
    val status = (digits.charAt(0) - '0') * 100 + (digits.charAt(1) - '0') * 10 + (digits.charAt(2) - '0')
    if (status < 100 || status > 599) return H1Error.InvalidMessage("invalid status code: '" + digits + "'")
    val reason = content.substring(13)
    if (!H1Validation.isReasonPhrase(reason)) H1Error.InvalidMessage("invalid reason phrase")
    else {
      respStatus = status
      respReason = reason
      null
    }
  }

  private def isDigits(s: String): Boolean = {
    var i = 0
    if (s.isEmpty) return false
    while (i < s.length) {
      if (s.charAt(i) < '0' || s.charAt(i) > '9') return false
      i += 1
    }
    true
  }

  /**
   * Validates a field line in place and records
   * `(nameOffset, nameLength, valueOffset, valueLength)` in the scratch fields
   * as absolute buffer positions with the value OWS-trimmed. Mirrors
   * [[parseHeaderField]] but never materialises a `String`; the decoder keeps
   * the section as one byte block. Returns `null` on success and the error
   * otherwise, so a valid field allocates nothing.
   */
  private def parseHeaderFieldRange(start: Int, end: Int): H1Error | Null = {
    val first      = buffer(start) & 0xff
    if (first == ' ' || first == '\t')
      return H1Error.InvalidMessage("obs-fold continuation is forbidden")
    var colon      = start
    while (colon < end && buffer(colon) != ':') colon += 1
    if (colon >= end || colon == start) return H1Error.InvalidMessage("header field without a colon")
    val before     = buffer(colon - 1) & 0xff
    if (before == ' ' || before == '\t')
      return H1Error.InvalidMessage("whitespace before the header colon")
    var i          = start
    while (i < colon) {
      if (!H1Validation.isTokenByte(buffer(i)))
        return H1Error.InvalidMessage("invalid header name: '" + latin1(start, colon) + "'")
      i += 1
    }
    var valueStart = colon + 1
    var valueEnd   = end
    while (valueStart < valueEnd && isOWS(buffer(valueStart))) valueStart += 1
    while (valueEnd > valueStart && isOWS(buffer(valueEnd - 1))) valueEnd -= 1
    i = valueStart
    while (i < valueEnd) {
      if (!H1Validation.isHeaderValueByte(buffer(i)))
        return H1Error.InvalidMessage("invalid header value")
      i += 1
    }
    fieldNameOffset = start
    fieldNameLength = colon - start
    fieldValueOffset = valueStart
    fieldValueLength = valueEnd - valueStart
    null
  }

  private def isOWS(b: Byte): Boolean = {
    val value = b & 0xff
    value == ' ' || value == '\t'
  }

  private def parseHeaderField(content: String): Either[H1Error, H1Header] = {
    val first  = if (content.isEmpty) ' ' else content.charAt(0)
    if (first == ' ' || first == '\t') return Left(H1Error.InvalidMessage("obs-fold continuation is forbidden"))
    val colon  = content.indexOf(':')
    if (colon <= 0) return Left(H1Error.InvalidMessage("header field without a colon"))
    val before = content.charAt(colon - 1)
    if (before == ' ' || before == '\t') return Left(H1Error.InvalidMessage("whitespace before the header colon"))
    val name   = content.substring(0, colon)
    val value  = H1Validation.trimOWS(content.substring(colon + 1))
    if (!H1Validation.isToken(name)) Left(H1Error.InvalidMessage("invalid header name: '" + name + "'"))
    else if (!H1Validation.isHeaderValue(value)) Left(H1Error.InvalidMessage("invalid header value"))
    else Right(H1Header(name, value))
  }

  private def isNoBody(status: Int, requestMethod: String): Boolean =
    (status >= 100 && status <= 199) || status == 204 || status == 304 ||
      H1Validation.equalsIgnoreCase(requestMethod, "HEAD")

  private val emptyChunk: Chunk[Byte] = Chunk.fromArray(new Array[Byte](0))

  private def copyChunk(from: Int, length: Int): Chunk[Byte] = {
    val out = new Array[Byte](length)
    System.arraycopy(buffer, from, out, 0, length)
    Chunk.fromArray(out)
  }
}

private[h1] object H1Decoder {
  sealed trait RequestState {
    def id: Int
  }
  case object ReqLine      extends RequestState {
    val id: Int = H1Trace.State.ReqLine
  }
  case object Headers      extends RequestState {
    val id: Int = H1Trace.State.Headers
  }
  case object AfterHeaders extends RequestState {
    val id: Int = H1Trace.State.AfterHeaders
  }
  case object BodyFixed    extends RequestState {
    val id: Int = H1Trace.State.BodyFixed
  }
  case object ChunkSize    extends RequestState {
    val id: Int = H1Trace.State.ChunkSize
  }
  case object ChunkData    extends RequestState {
    val id: Int = H1Trace.State.ChunkData
  }
  case object ChunkTrailer extends RequestState {
    val id: Int = H1Trace.State.ChunkTrailer
  }

  sealed trait ResponseState
  case object RespStatusLine   extends ResponseState
  case object RespHeaders      extends ResponseState
  case object RespAfterHeaders extends ResponseState
  case object RespBodyFixed    extends ResponseState
  case object RespChunkSize    extends ResponseState
  case object RespChunkData    extends ResponseState
  case object RespTrailers     extends ResponseState

  sealed trait LineResult
  final case class LineBlocked(resume: Int)                                 extends LineResult
  final case class LineFound(contentStart: Int, contentEnd: Int, next: Int) extends LineResult
  final case class LineFailed(error: H1Error)                               extends LineResult

  /**
   * Outcome of one decoder state step. The two productive shapes are
   * `case object`s so a step that advances or blocks allocates nothing; only
   * [[Fail]] is constructed, and only on the path that poisons the connection.
   *
   * Replaces the previous `Either[H1Error, Boolean]`, which allocated a `Right`
   * (plus a boxed `Boolean`) for every state transition of every message - one
   * per request line, one per header field, one per body/chunk step.
   */
  sealed trait Step
  object Step {

    /** The step made progress; run the next state. */
    case object Continue extends Step

    /** The step needs more bytes; stop until the next feed. */
    case object Blocked extends Step

    /** The step failed; poison the connection with `error`. */
    final case class Fail(error: H1Error) extends Step
  }

  /**
   * Result of one [[H1Decoder.pullBody]] call for a streamed request body.
   * `Data` is one de-framed chunk, `End` is the framing terminator, `NeedMore`
   * means the buffer holds no complete unit yet, and `Failed` is the terminal
   * body error (also replayable on later pulls).
   */
  sealed trait BodyPull
  object BodyPull {
    final case class Data(chunk: Chunk[Byte]) extends BodyPull
    case object End                           extends BodyPull
    case object NeedMore                      extends BodyPull
    final case class Failed(error: H1Error)   extends BodyPull
  }
}
