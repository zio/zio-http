package zio.http.h1

import zio.blocks.chunk.Chunk
import zio.test._

import zio.http.stream.StreamError

/**
 * The frozen `H1RequestSmugglingSpec` corpus re-driven through the
 * machine-backed sink path.
 *
 * The corpus file itself is untouched: every vector below is copied verbatim
 * from it, and the assertion is that the machine path classifies the same
 * vector with the same `H1Error` class, the same terminal status (400/413/417)
 * and the same poison contract as the frozen suite pins. A legal lookalike
 * decodes afterwards, so a machine path that over-rejects fails here too.
 */
object H1MachineSmugglingGuardSpec extends ZIOSpecDefault {

  private val limits = H1Limits.Default

  private def wire(s: String): Chunk[Byte] =
    Chunk.fromArray(s.getBytes("ISO-8859-1"))

  private final case class Vector(name: String, raw: String, expected: Class[?])

  private val ambiguous = classOf[H1Error.AmbiguousFraming]
  private val invalid   = classOf[H1Error.InvalidMessage]
  private val tooLarge  = classOf[H1Error.BodyTooLarge]
  private val expect    = classOf[H1Error.UnsupportedExpectation]

  private val vectors: List[Vector] = List(
    Vector(
      "CL.TE",
      "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "TE.CL",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "conflicting Content-Length",
      "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "duplicated identical Content-Length",
      "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\nContent-Length: 5\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "duplicated Transfer-Encoding",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n",
      ambiguous,
    ),
    Vector("unsupported gzip coding", "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n\r\n", ambiguous),
    Vector(
      "transfer coding list",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip, chunked\r\n\r\n",
      ambiguous,
    ),
    Vector("empty Transfer-Encoding", "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding:\r\n\r\n", ambiguous),
    Vector("whitespace before the colon", "POST /echo HTTP/1.1\r\nHost : x\r\nContent-Length: 0\r\n\r\n", invalid),
    Vector("control byte in a value", "POST /echo HTTP/1.1\r\nHost: x\u0001\r\nContent-Length: 0\r\n\r\n", invalid),
    Vector("control byte in a name", "POST /echo HTTP/1.1\r\nHo\u007fst: x\r\nContent-Length: 0\r\n\r\n", invalid),
    Vector("whitespace in the target", "GET /vic tim HTTP/1.1\r\nHost: x\r\n\r\n", invalid),
    Vector("bare LF", "GET /echo HTTP/1.1\nHost: x\n\n", invalid),
    Vector("high byte in a name", "POST /echo HTTP/1.1\r\nHo\u00ffst: x\r\nContent-Length: 0\r\n\r\n", invalid),
    Vector(
      "high byte in a value",
      "POST /echo HTTP/1.1\r\nHost: x\r\nX-High: v\u00ff\r\nContent-Length: 0\r\n\r\n",
      invalid,
    ),
    Vector("obs-fold", "POST /echo HTTP/1.1\r\nHost: x\r\n X-Folded: 1\r\nContent-Length: 0\r\n\r\n", invalid),
    Vector(
      "Trailer without chunked",
      "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\nTrailer: X-Sum\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "Content-Length inside trailers",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nContent-Length: 5\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "Transfer-Encoding inside trailers",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nTransfer-Encoding: chunked\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "corrupt chunk terminator",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhelloXX\r\n0\r\n\r\n",
      invalid,
    ),
    Vector("oversize declared body", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 2000000\r\n\r\n", tooLarge),
    Vector(
      "Content-Length inner whitespace",
      "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 1 0\r\n\r\n",
      invalid,
    ),
    Vector("non-numeric Content-Length", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 12a\r\n\r\n", invalid),
    Vector("negative Content-Length", "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: -5\r\n\r\n", invalid),
    Vector(
      "chunk extensions",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5;ext=x\r\nhello\r\n0\r\n\r\n",
      invalid,
    ),
    Vector(
      "empty chunk-size line",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n\r\n",
      invalid,
    ),
    Vector(
      "unannounced trailer",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nX-Other: 1\r\n\r\n",
      ambiguous,
    ),
    Vector(
      "unsupported Expect",
      "POST /echo HTTP/1.1\r\nHost: x\r\nExpect: nope\r\nContent-Length: 1\r\n\r\n",
      expect,
    ),
    Vector(
      "multiple Expect headers",
      "POST /echo HTTP/1.1\r\nHost: x\r\nExpect: 100-continue\r\nExpect: 100-continue\r\nContent-Length: 0\r\n\r\n",
      expect,
    ),
    Vector(
      "over the retention bound",
      "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n100001\r\n",
      tooLarge,
    ),
  )

  /**
   * Vectors the decoder rejects before (or without) asking the sink: line and
   * header grammar, header bounds, and chunk-line syntax are byte-level scan
   * work, not framing policy. Everything else is decided by the machine.
   */
  private val decoderStructural = Set(
    "whitespace before the colon",
    "control byte in a value",
    "control byte in a name",
    "whitespace in the target",
    "bare LF",
    "high byte in a name",
    "high byte in a value",
    "obs-fold",
    "corrupt chunk terminator",
    "chunk extensions",
    "empty chunk-size line",
  )

  private def machineDecoder(): (H1Decoder, H1MachineSink) = {
    val sink = new H1MachineSink(limits)
    (new H1Decoder(limits, _ => BodyPolicy.Buffer).withBodySink(sink), sink)
  }

  override def spec =
    suite("H1MachineSmugglingGuardSpec")(
      test("every frozen corpus vector is rejected through the machine path with the same error class") {
        val outcomes = vectors.map { vector =>
          val (decoder, sink) = machineDecoder()
          val result          = decoder.feed(wire(vector.raw))
          val error           = result.left.toOption
          val poisonedReuse   = decoder.feed(wire("GET / HTTP/1.1\r\nHost: x\r\n\r\n")) match {
            case Left(_: H1Error.DecoderPoisoned) => true
            case _                                => false
          }
          val classMatch      = error.exists(vector.expected.isInstance)
          val failureMatch    =
            decoderStructural.contains(vector.name) || sink.failure == error
          val statusMatch     = error.exists(e => H1MachineSink.statusOf(e) == StreamError.H1(e).h1Status)
          classMatch && failureMatch && statusMatch && decoder.poisoned && poisonedReuse &&
          decoder.bufferedBytes == 0
        }

        assertTrue(outcomes.zip(vectors).forall { case (ok, _) => ok })
      },
      test("the mapped status is 400 for malformed framing, 413 for oversize and 417 for a bad Expect") {
        val byName = vectors.map { vector =>
          val (decoder, _) = machineDecoder()
          vector.name -> decoder.feed(wire(vector.raw)).left.toOption.map(H1MachineSink.statusOf)
        }.toMap

        assertTrue(
          byName("CL.TE").contains(400),
          byName("duplicated Transfer-Encoding").contains(400),
          byName("oversize declared body").contains(413),
          byName("over the retention bound").contains(413),
          byName("unsupported Expect").contains(417),
          byName("multiple Expect headers").contains(417),
        )
      },
      test("the same vectors are rejected identically by the default assembling sink") {
        val outcomes = vectors.map { vector =>
          val default = new H1Decoder()
          val machine = machineDecoder()._1
          val left    = default.feed(wire(vector.raw))
          val right   = machine.feed(wire(vector.raw))

          left.left.map(_.getClass) == right.left.map(_.getClass) &&
          default.poisoned == machine.poisoned
        }

        assertTrue(outcomes.forall(identity))
      },
      test("a complete request on the same bytes is not smuggled through the machine path") {
        val (decoder, sink) = machineDecoder()
        // The classic CL.TE payload: the head is fatal, so the GET victim on the
        // same bytes is never decoded, never emitted and never dispatched.
        val result          = decoder.feed(
          wire(
            "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n" +
              "0\r\n\r\nGET /victim HTTP/1.1\r\nHost: x\r\n\r\n",
          ),
        )

        assertTrue(
          result.left.exists(_.isInstanceOf[H1Error.AmbiguousFraming]),
          sink.failure.exists(_.isInstanceOf[H1Error.AmbiguousFraming]),
          decoder.poisoned,
        )
      },
      test("legal lookalikes still decode through the machine path") {
        val legal = List(
          "POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\n\r\nabcd",
          "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nabcd\r\n0\r\n\r\n",
          "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n0\r\nX-Sum: 1\r\n\r\n",
          "POST /echo HTTP/1.1\r\nHost: x\r\nExpect: 100-continue\r\nContent-Length: 1\r\n\r\na",
          "GET /echo HTTP/1.1\r\nHost: x\r\n\r\n",
        )

        val outcomes = legal.map { raw =>
          val (decoder, sink) = machineDecoder()
          val result          = decoder.feed(wire(raw))
          result.exists(_.length == 1) && !decoder.poisoned && sink.failure.isEmpty
        }

        assertTrue(outcomes.forall(identity))
      },
    )
}
