package zio.http.h2

import java.io.{ByteArrayOutputStream, IOException, PipedInputStream, PipedOutputStream}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import zio._
import zio.blocks.chunk.Chunk
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h2.H2Frame._
import zio.http.h2.hpack.{HeaderField, Hpack}

/**
 * Deterministic shutdown-versus-admission race for the graceful-drain GOAWAY: a
 * stream admitted while a graceful drain is racing must either be covered by
 * the advertised last-stream-id or be refused (never processed while above the
 * advertised id).
 */
object H2DrainGoAwayRaceSpec extends ZIOSpecDefault {

  private def decodeFrames(bytes: Array[Byte]): List[H2Frame] = {
    var buffer = Chunk.fromArray(bytes)
    var frames = List.empty[H2Frame]
    var done   = false
    while (!done) {
      FrameCodec.decode(buffer) match {
        case Right((frame, rest)) =>
          frames = frames :+ frame
          buffer = rest
        case Left(_)              =>
          done = true
      }
    }
    frames
  }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2DrainGoAwayRaceSpec")(
      test("graceful drain racing stream admission advertises every processed stream") {
        ZIO.attemptBlocking {
          val preface  = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
          val settings = FrameCodec.encode(Settings(ack = false, Nil)).toArray
          val headers  = FrameCodec
            .encode(
              Headers(
                streamId = 1,
                headerBlock = Hpack.encode(
                  List(
                    HeaderField(":method", "GET"),
                    HeaderField(":path", "/"),
                    HeaderField(":scheme", "http"),
                    HeaderField(":authority", "localhost"),
                  ),
                ),
                endStream = true,
                endHeaders = true,
              ),
            )
            .toArray
          val input    = new PipedInputStream(64 * 1024)
          val feeder   = new PipedOutputStream(input)
          val output   = new ByteArrayOutputStream()
          val conn     = new H2Connection(input, output, maxConcurrentStreams = 10, drainTimeoutMs = 5000L)

          val entered   = new CountDownLatch(1)
          val release   = new CountDownLatch(1)
          val opened    = new CountDownLatch(1)
          val processed = new AtomicInteger(0)

          // Pause the reader inside the admission gate after it observed
          // going-away = false and before the new stream opens.
          conn.streamAdmissionHook = new Runnable {
            def run(): Unit = {
              entered.countDown()
              release.await(10, TimeUnit.SECONDS)
            }
          }

          val reader = Thread
            .ofVirtual()
            .name("h2-drain-race-reader")
            .start(() =>
              try {
                conn.run { _ =>
                  processed.incrementAndGet()
                  opened.countDown()
                }
              } catch {
                case _: IOException => ()
              },
            )

          val drainThread = new Thread(
            () => conn.drain(),
            "h2-drain-race-shutdown",
          )

          try {
            feeder.write(preface ++ settings ++ headers)
            feeder.flush()

            val reachedAdmission = entered.await(5, TimeUnit.SECONDS)
            drainThread.start()
            // Wait until the graceful drain is actually blocked on the
            // admission gate held by the paused reader; no sleep/poll.
            val deadline         = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
            var blocked          = false
            while (!blocked && drainThread.isAlive && java.lang.System.nanoTime() < deadline) {
              blocked = drainThread.getState == Thread.State.BLOCKED
              if (!blocked) Thread.onSpinWait()
            }

            release.countDown()
            drainThread.join(5000L)

            val streamOpened = opened.await(5, TimeUnit.SECONDS)
            val frames       = decodeFrames(output.toByteArray)
            val goAway       = frames.collectFirst { case g: GoAway => g }

            assertTrue(
              reachedAdmission,
              blocked,
              !drainThread.isAlive,
              streamOpened,
              processed.get() == 1,
              goAway.exists(_.lastStreamId == 1),
              goAway.exists(_.errorCode == H2Error.Code.NO_ERROR),
            )
          } finally {
            release.countDown()
            conn.closeNow()
            try feeder.close()
            catch { case _: IOException => () }
            try input.close()
            catch { case _: IOException => () }
            reader.join(5000L)
          }
        }
      },
    ) @@ sequential
}
