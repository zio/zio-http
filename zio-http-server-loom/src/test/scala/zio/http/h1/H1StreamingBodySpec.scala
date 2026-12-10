package zio.http.h1

import zio.blocks.chunk.Chunk
import zio.test._

import zio.http.stream.Phase

/**
 * Drip-fed request bodies decoded through the machine-backed sink path.
 *
 * The decoder still owns the byte scan; `H1MachineSink` + `H1StreamMachine` own
 * framing legality, caps and the body lifecycle. These tests prove the machine
 * path is byte-identical to the assembling path for every legal framing under
 * arbitrary segmentation, and that the machine's demand and terminal phase
 * track the message exactly.
 */
object H1StreamingBodySpec extends ZIOSpecDefault {

  private val limits = H1Limits.Default

  private def wire(s: String): Chunk[Byte] =
    Chunk.fromArray(s.getBytes("ISO-8859-1"))

  private final case class Decoded(
    requests: List[H1Request],
    failure: Option[H1Error],
    scannedBytes: Long,
    bufferedBytes: Int,
    poisoned: Boolean,
  )

  /** Feeds `bytes` one byte at a time through the given sink. */
  private def drip(bytes: Chunk[Byte], sink: H1BodySink, policy: BodyPolicy = BodyPolicy.Buffer): Decoded = {
    val decoder  = new H1Decoder(limits, _ => policy).withBodySink(sink)
    var requests = List.empty[H1Request]
    var failure  = Option.empty[H1Error]
    var index    = 0
    while (index < bytes.length && failure.isEmpty) {
      decoder.feed(bytes.slice(index, index + 1)) match {
        case Right(msgs) => requests = requests ++ msgs
        case Left(error) => failure = Some(error)
      }
      index += 1
    }
    Decoded(requests, failure, decoder.scannedBytes, decoder.bufferedBytes, decoder.poisoned)
  }

  /** Feeds `bytes` in `step`-sized slices through the given sink. */
  private def chunks(bytes: Chunk[Byte], step: Int, sink: H1BodySink): Decoded = {
    val decoder  = new H1Decoder(limits, _ => BodyPolicy.Buffer).withBodySink(sink)
    var requests = List.empty[H1Request]
    var failure  = Option.empty[H1Error]
    var index    = 0
    while (index < bytes.length && failure.isEmpty) {
      val slice = bytes.slice(index, math.min(index + step, bytes.length))
      decoder.feed(slice) match {
        case Right(msgs) => requests = requests ++ msgs
        case Left(error) => failure = Some(error)
      }
      index += step
    }
    Decoded(requests, failure, decoder.scannedBytes, decoder.bufferedBytes, decoder.poisoned)
  }

  private def machineSink(): H1MachineSink = new H1MachineSink(limits)

  private def assemblingSink(): H1BodySink = H1BodySink.assembling(limits)

  private val fixedBody   = wire("POST /s HTTP/1.1\r\nHost: x\r\nContent-Length: 11\r\n\r\nhello world")
  private val chunkedBody = wire(
    "POST /u HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
      "5\r\nhello\r\n6\r\n world\r\n0\r\nX-Sum: 1\r\n\r\n",
  )
  private val pipelined   = wire(
    "POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc" +
      "GET /b HTTP/1.1\r\nHost: x\r\n\r\n" +
      "POST /c HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nde\r\n0\r\n\r\n",
  )

  override def spec =
    suite("H1StreamingBodySpec")(
      suite("drip-fed fixed bodies")(
        test("a one-byte-per-feed fixed body decodes identically through the machine sink") {
          val machine = drip(fixedBody, machineSink())
          val plain   = drip(fixedBody, assemblingSink())

          assertTrue(
            machine.failure.isEmpty,
            machine.requests == plain.requests,
            machine.requests.map(_.body) == List(wire("hello world")),
            machine.scannedBytes == plain.scannedBytes,
            machine.bufferedBytes == 0,
            !machine.poisoned,
          )
        },
        test("the machine tracks remaining demand down to zero while the body streams in") {
          val sink    = machineSink()
          val decoder = new H1Decoder(limits, _ => BodyPolicy.Buffer).withBodySink(sink)
          val bytes   = fixedBody
          val demands = List.newBuilder[Int]
          var index   = 0
          var emitted = List.empty[H1Request]
          while (index < bytes.length) {
            decoder.feed(bytes.slice(index, index + 1)) match {
              case Right(msgs) => emitted = emitted ++ msgs
              case Left(_)     => ()
            }
            demands += sink.demand
            index += 1
          }

          val observed = demands.result().filter(_ > 0)
          assertTrue(
            emitted.length == 1,
            emitted.head.body == wire("hello world"),
            observed.nonEmpty,
            observed.forall(value => value > 0 && value <= 11),
            sink.demand == 0,
            sink.phase == Phase.HalfClosedRemote,
          )
        },
        test("a zero-length declared body ends at the head through the machine") {
          val machine = drip(wire("POST /zero HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n"), machineSink())

          assertTrue(
            machine.failure.isEmpty,
            machine.requests.map(_.body) == List(Chunk.empty),
            machine.requests.map(_.framing) == List(H1BodyFraming.Fixed(0L)),
          )
        },
        test("a body split into unequal slices decodes identically for every slice size") {
          val outcomes = List(1, 2, 3, 5, 8, 13, 64).map { step =>
            val machine = chunks(fixedBody, step, machineSink())
            val plain   = chunks(fixedBody, step, assemblingSink())
            machine.requests == plain.requests && machine.scannedBytes == plain.scannedBytes
          }

          assertTrue(outcomes.forall(identity))
        },
      ),
      suite("drip-fed chunked bodies")(
        test("a one-byte-per-feed chunked body with trailers decodes identically") {
          val machine = drip(chunkedBody, machineSink())
          val plain   = drip(chunkedBody, assemblingSink())

          assertTrue(
            machine.failure.isEmpty,
            machine.requests == plain.requests,
            machine.requests.map(_.body) == List(wire("hello world")),
            machine.requests.map(_.trailers) == List(H1Headers(List(H1Header("X-Sum", "1")))),
            machine.scannedBytes == plain.scannedBytes,
            !machine.poisoned,
          )
        },
        test("the chunked machine phase is closed-remote and silent after the terminal chunk") {
          val sink    = machineSink()
          val decoder = new H1Decoder(limits, _ => BodyPolicy.Buffer).withBodySink(sink)
          decoder.feed(chunkedBody)

          assertTrue(
            sink.phase == Phase.HalfClosedRemote,
            sink.demand == 0,
            sink.failure.isEmpty,
          )
        },
        test("a chunked body over the retention bound fails through the machine with 413") {
          val tight   = H1Limits.Default.copy(maxUndecodedBytes = 8)
          val machine = new H1MachineSink(tight)
          val decoder = new H1Decoder(tight, _ => BodyPolicy.Buffer).withBodySink(machine)

          val result = decoder.feed(
            wire("POST /big HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n9\r\n123456789\r\n0\r\n\r\n"),
          )

          assertTrue(
            result.left.exists(_.isInstanceOf[H1Error.BodyTooLarge]),
            machine.failure.exists(_.isInstanceOf[H1Error.BodyTooLarge]),
            H1MachineSink.statusOf(machine.failure.get) == 413,
            decoder.poisoned,
            sinkOut(machine) == List(zio.http.stream.Out.Respond(413), zio.http.stream.Out.CloseConnection),
          )
        },
        test("a corrupt chunk terminator still poisons before the machine is asked about data") {
          val sink    = machineSink()
          val decoder = new H1Decoder(limits, _ => BodyPolicy.Buffer).withBodySink(sink)
          // 5 declares five bytes, but the chunk body is 'hellX': the CRLF
          // check sees 'X' where CR is required. The terminator is byte-level
          // syntax, so the decoder rejects it and never delivers the chunk.
          val result  = decoder.feed(
            wire("POST /u HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhelloXX\r\n0\r\n\r\n"),
          )

          assertTrue(
            result.left.exists(_.isInstanceOf[H1Error.InvalidMessage]),
            decoder.poisoned,
            sink.failure.isEmpty,
            sink.phase != Phase.Failed,
          )
        },
      ),
      suite("policy and pipelining")(
        test("Discard through the machine keeps the message sequence and scan work identical") {
          val kept      = drip(chunkedBody, machineSink(), BodyPolicy.Buffer)
          val discarded = drip(chunkedBody, machineSink(), BodyPolicy.Discard)

          assertTrue(
            discarded.failure.isEmpty,
            discarded.requests.map(_.body) == List(Chunk.empty),
            discarded.requests.map(_.trailers) == kept.requests.map(_.trailers),
            discarded.scannedBytes == kept.scannedBytes,
            discarded.bufferedBytes == 0,
          )
        },
        test("a drip-fed pipelined burst keeps machine state per message") {
          val machine = drip(pipelined, machineSink())
          val plain   = drip(pipelined, assemblingSink())

          assertTrue(
            machine.failure.isEmpty,
            machine.requests.map(_.target) == List("/a", "/b", "/c"),
            machine.requests == plain.requests,
            machine.bufferedBytes == 0,
          )
        },
        test("a discarded 404-style body still consumes exactly its framing bytes") {
          val sink    = machineSink()
          val decoder = new H1Decoder(limits, _ => BodyPolicy.Discard).withBodySink(sink)
          val result  = decoder.feed(
            wire(
              "POST /missing HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello" +
                "GET /next HTTP/1.1\r\nHost: x\r\n\r\n",
            ),
          )

          assertTrue(
            result.exists(_.map(_.target) == List("/missing", "/next")),
            result.exists(_.head.body.isEmpty),
            decoder.bufferedBytes == 0,
          )
        },
      ),
    )

  private def sinkOut(sink: H1MachineSink): List[zio.http.stream.Out] = sink.out
}
