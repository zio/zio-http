package zio.http

import zio._
import zio.test.TestAspect.sequential
import zio.test._

/**
 * Pure cleartext preface-selection contract.
 *
 * Pins the per-connection decision before any socket exists:
 *   - the exact 24-byte client connection preface (RFC 9113 section 3.1)
 *     identifies H2C only when complete;
 *   - any diverged opening bytes select H1 with exactly-once replay;
 *   - a near-preface (long exact-prefix match that then diverges) rejects
 *     rather than downgrading to H1;
 *   - selection honors the configured [[ProtocolSet]] (missing members fail
 *     typed via `Negotiation.selectForPreface`, never silently downgrade);
 *   - no h2c Upgrade semantics exist anywhere on this path.
 */
object CleartextPrefaceDispatchSpec extends ZIOSpecDefault {

  private val PrefaceText = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

  private def ascii(text: String): Array[Byte] =
    text.getBytes(java.nio.charset.StandardCharsets.US_ASCII)

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("CleartextPrefaceDispatchSpec")(
      test("exact 24-byte preface identifies H2C") {
        ZIO.attempt {
          val bytes = ascii(PrefaceText)
          assertTrue(
            bytes.length == CleartextPrefaceDispatch.PrefaceLength,
            CleartextPrefaceDispatch.isH2Preface(bytes),
            CleartextPrefaceDispatch.classify(bytes) == CleartextPrefaceDispatch.Decision.H2,
          )
        }
      },
      test("H1 opening bytes select H1 for replay") {
        ZIO.attempt {
          val bytes = ascii("GET /ok HTTP/1.1\r\n")
          assertTrue(
            !CleartextPrefaceDispatch.isH2Preface(bytes),
            CleartextPrefaceDispatch.classify(bytes) == CleartextPrefaceDispatch.Decision.H1,
          )
        }
      },
      test("every strict prefix of the preface is still possible H2") {
        ZIO.attempt {
          val full   = ascii(PrefaceText)
          var index  = 0
          var failed = false
          while (index < full.length && !failed) {
            val prefix = java.util.Arrays.copyOf(full, index)
            if (CleartextPrefaceDispatch.classify(prefix) != CleartextPrefaceDispatch.Decision.NeedMore)
              failed = true
            index += 1
          }
          assertTrue(!failed)
        }
      },
      test("near-preface divergence rejects instead of downgrading") {
        ZIO.attempt {
          val typo = ascii("PRI * HTTP/2.0\r\n\r\nXM\r\n\r\n")
          assertTrue(
            CleartextPrefaceDispatch.classify(typo) == CleartextPrefaceDispatch.Decision.Reject,
            CleartextPrefaceDispatch.isNearPreface(typo),
            !CleartextPrefaceDispatch.isNearPreface(ascii("GET /ok HTTP/1.1\r\n")),
          )
        }
      },
      test("selection honors the configured protocol set") {
        ZIO.attempt {
          val preface = ascii(PrefaceText)
          val h1bytes = ascii("GET /ok HTTP/1.1\r\n")
          assertTrue(
            CleartextPrefaceDispatch.select(ProtocolSet.h1h2c, preface) == Right(AppProtocol.H2C),
            CleartextPrefaceDispatch.select(ProtocolSet.h1h2c, h1bytes) == Right(AppProtocol.Http1),
            CleartextPrefaceDispatch.select(ProtocolSet.h1Only, preface).isLeft,
            CleartextPrefaceDispatch.select(ProtocolSet.h2cOnly, h1bytes).isLeft,
          )
        }
      },
      test("empty input needs more bytes, never a silent decision") {
        ZIO.attempt {
          assertTrue(
            CleartextPrefaceDispatch.classify(Array.emptyByteArray) == CleartextPrefaceDispatch.Decision.NeedMore,
          )
        }
      },
      test("sniff replays H1 bytes exactly once and rejects truncated EOF") {
        ZIO.attempt {
          val h1     = ascii("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
          val out    = CleartextPrefaceDispatch.sniff(new java.io.ByteArrayInputStream(h1), 1000L)
          val replay = out match {
            case CleartextPrefaceDispatch.SniffOutcome.ToH1(in) =>
              val buf = new java.io.ByteArrayOutputStream()
              val tmp = new Array[Byte](64)
              var n   = in.read(tmp)
              while (n >= 0) {
                buf.write(tmp, 0, n)
                n = in.read(tmp)
              }
              new String(buf.toByteArray, java.nio.charset.StandardCharsets.US_ASCII)
            case other                                          => "unexpected:" + other
          }
          val eof    = CleartextPrefaceDispatch.sniff(
            new java.io.ByteArrayInputStream(java.util.Arrays.copyOf(ascii(PrefaceText), 12)),
            1000L,
          )
          assertTrue(
            replay == new String(h1, java.nio.charset.StandardCharsets.US_ASCII),
            eof == CleartextPrefaceDispatch.SniffOutcome.Reject,
          )
        }
      },
      test("connector literals stay in sync with the documented defaults") {
        ZIO.attempt {
          val connector = Connector(bind = BindAddress.localhost(0))
          assertTrue(
            connector.prefaceTimeoutMs == Connector.DefaultPrefaceTimeoutMs,
            connector.maxHalfPrefaceConnections == Connector.DefaultMaxHalfPrefaceConnections,
          )
        }
      },
    ) @@ sequential
}
