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

package zio.http.netty

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import zio._
import zio.test._

import zio.http.ZIOHttpSpec

import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.channel.{ChannelHandlerContext, ChannelOutboundHandlerAdapter}
import io.netty.handler.codec.http.{DefaultHttpContent, DefaultLastHttpContent}

/**
 * Regression test for the pre-connect Buffering window in `AsyncBodyReader`.
 *
 * Before any consumer calls `connect`, the reader buffers incoming body chunks
 * on the heap and asks Netty for more (`ctx.read()`). Without a cap, a fast
 * producer (e.g. a localhost upload) can fill the heap during the few
 * milliseconds it takes the route handler to call `request.body.asStream` and
 * start pulling. See issue #3173.
 *
 * `EmbeddedChannel.writeInbound` ignores `autoRead`, so we cannot verify the
 * fix by checking that buffered bytes stay below the cap. Instead we count the
 * outbound `read()` requests AsyncBodyReader makes — the cap should make those
 * calls stop, which is what enforces TCP back-pressure on a real socket.
 */
object AsyncBodyReaderSpec extends ZIOHttpSpec {

  private final class TestReader(maxPreConnectBufferSize: Int)
      extends AsyncBodyReader(timeoutMillis = None, maxPreConnectBufferSize = maxPreConnectBufferSize)

  /** Outbound handler placed before AsyncBodyReader to count `ctx.read()`. */
  private final class ReadCounter extends ChannelOutboundHandlerAdapter {
    val count                                           = new AtomicInteger(0)
    override def read(ctx: ChannelHandlerContext): Unit = {
      count.incrementAndGet()
      ctx.read(): Unit
    }
  }

  private def setup(cap: Int): (ReadCounter, EmbeddedChannel) = {
    val counter = new ReadCounter
    val ch      = new EmbeddedChannel(new TestReader(maxPreConnectBufferSize = cap))
    // addFirst places counter at the head of the pipeline, so outbound `read`
    // events from AsyncBodyReader pass through it on their way to the channel.
    ch.pipeline().addFirst(counter): Unit
    (counter, ch)
  }

  private def feed(ch: EmbeddedChannel, chunkBytes: Int, count: Int): Unit = {
    val payload = new Array[Byte](chunkBytes)
    var i       = 0
    while (i < count) {
      ch.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(payload))): Unit
      i += 1
    }
  }

  /**
   * Aggregates a `bodySize` body sent in 8 KB chunks, announced as
   * `contentLength`.
   */
  private def aggregate(bodySize: Int, contentLength: Option[Long]): Task[(Chunk[Byte], Chunk[Byte])] = {
    val payload   = Chunk.fromArray(Array.tabulate[Byte](bodySize)(i => (i % 251).toByte))
    val reader    = new TestReader(AsyncBodyReader.DefaultMaxPreConnectBufferSize)
    val ch        = new EmbeddedChannel(reader)
    val connected = new AtomicBoolean(false)
    val body      = NettyBody.fromAsync(
      { callback =>
        reader.connect(callback)
        connected.set(true)
      },
      contentLength,
    )
    for {
      fiber  <- body.asChunk.fork
      _      <- ZIO.succeed(connected.get).repeatUntil(identity)
      _      <- ZIO.succeed {
        payload.grouped(8 * 1024).foreach { chunk =>
          ch.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(chunk.toArray)))
        }
        ch.writeInbound(new DefaultLastHttpContent())
      }
      result <- fiber.join
    } yield (payload, result)
  }

  override def spec: Spec[TestEnvironment with Scope, Any] =
    suite("AsyncBodyReader")(
      test("Buffering state stops requesting reads once pre-connect cap is reached") {
        ZIO.attempt {
          val cap           = 64 * 1024
          val chunkSz       = 8 * 1024
          val (counter, ch) = setup(cap)
          // Feed 100 chunks of 8 KB = 800 KB, far above the 64 KB cap.
          feed(ch, chunkBytes = chunkSz, count = 100)

          // Without the fix, AsyncBodyReader would request a read after every
          // chunk (~100 reads). With the cap, a read is requested only while
          // bufferedBytes < cap; the chunk that pushes bufferedBytes to `cap`
          // is buffered but does not trigger another read. Expected reads:
          // (cap - 1) / chunkSz = 7.
          val expectedReads = (cap - 1) / chunkSz
          val reads         = counter.count.get()
          assertTrue(reads == expectedReads)
        }
      },
      test("Buffering state keeps requesting reads while under cap") {
        ZIO.attempt {
          val cap           = 64 * 1024
          val chunkSz       = 1024
          val (counter, ch) = setup(cap)
          feed(ch, chunkBytes = chunkSz, count = 4)
          // 4 KB buffered, well below 64 KB cap → reader still asking for more.
          val reads         = counter.count.get()
          assertTrue(reads == 4)
        }
      },
      suite("aggregating")(
        test("a body that matches its content length") {
          aggregate(bodySize = 1024 * 1024, contentLength = Some(1024L * 1024)).map { case (payload, result) =>
            assertTrue(result == payload)
          }
        },
        test("a body longer than its content length") {
          aggregate(bodySize = 1024 * 1024, contentLength = Some(200L * 1024)).map { case (payload, result) =>
            assertTrue(result == payload)
          }
        },
        test("a body shorter than its content length") {
          aggregate(bodySize = 200 * 1024, contentLength = Some(1024L * 1024)).map { case (payload, result) =>
            assertTrue(result == payload)
          }
        },
        test("a body without a content length") {
          aggregate(bodySize = 1024 * 1024, contentLength = None).map { case (payload, result) =>
            assertTrue(result == payload)
          }
        },
      ),
      suite("nextCapacity")(
        test("grows at most 4 times at once when the content length is bogus") {
          val size = 120 * 1024
          assertTrue(
            AsyncBodyReader
              .nextCapacity(capacity = 100 * 1024, size = size, contentLength = Long.MaxValue) == 400 * 1024,
            AsyncBodyReader
              .nextCapacity(capacity = 100 * 1024, size = size, contentLength = 8L * 1024 * 1024) == 400 * 1024,
          )
        },
        test("reaches exactly the content length of a body that matches it") {
          val contentLength = 3900 * 1000
          val sizes         = (16 * 1024 until contentLength by 16 * 1024) :+ contentLength
          val capacities    = sizes.scanLeft(100 * 1024) { (capacity, size) =>
            AsyncBodyReader.nextCapacity(capacity, size, contentLength.toLong)
          }
          val steps         = capacities.zip(capacities.tail)
          assertTrue(
            sizes.zip(capacities.tail).forall { case (size, capacity) => capacity >= size },
            steps.forall { case (before, after) => after <= before * 4 },
            capacities.last == contentLength,
          )
        },
        test("does not grow past the content length") {
          assertTrue(
            AsyncBodyReader.nextCapacity(
              capacity = 100 * 1024,
              size = 300 * 1024,
              contentLength = 200L * 1024,
            ) == 100 * 1024,
          )
        },
        test("stops growing once the next capacity would not fit in an array") {
          val capacity                           = 1638400000
          val sizes                              = (1 to 8).map(step => 1638400000 + step * 16 * 1024)
          def capacitiesFor(contentLength: Long) =
            sizes.scanLeft(capacity)((capacity, size) => AsyncBodyReader.nextCapacity(capacity, size, contentLength))
          def changes(capacities: Seq[Int])      = capacities.zip(capacities.tail).count { case (a, b) => a != b }
          val bogus                              = capacitiesFor(Long.MaxValue)
          val threeGigabytes                     = capacitiesFor(3L * 1000 * 1000 * 1000)
          assertTrue(
            bogus.forall(_ > 0),
            threeGigabytes.forall(_ > 0),
            changes(bogus) <= 1,
            changes(threeGigabytes) <= 1,
          )
        },
      ),
    )
}
