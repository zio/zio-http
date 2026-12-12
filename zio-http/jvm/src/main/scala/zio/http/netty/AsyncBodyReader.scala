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

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import scala.collection.mutable

import zio.Chunk
import zio.stacktracer.TracingImplicits.disableAutoTrace

import zio.http.netty.NettyBody.UnsafeAsync

import io.netty.buffer.ByteBufUtil
import io.netty.channel.{ChannelHandlerContext, SimpleChannelInboundHandler}
import io.netty.handler.codec.http.{HttpContent, LastHttpContent}
import io.netty.util.concurrent.ScheduledFuture

private[netty] abstract class AsyncBodyReader(
  timeoutMillis: Option[Long],
  maxPreConnectBufferSize: Int = AsyncBodyReader.DefaultMaxPreConnectBufferSize,
) extends SimpleChannelInboundHandler[HttpContent](true) { self =>
  import zio.http.netty.AsyncBodyReader._

  require(maxPreConnectBufferSize >= 0, "maxPreConnectBufferSize must be >= 0")

  private var state: State                    = State.Buffering
  private val buffer                          = new mutable.ArrayBuilder.ofByte()
  // Tracks `buffer` size while in `State.Buffering`, so we can apply back-pressure
  // before the consumer connects, and while aggregating. `ArrayBuilder#knownSize`
  // is unreliable on Scala 2.12, so we count bytes ourselves.
  private var bufferedBytes: Int              = 0
  // A lower bound of `buffer`'s capacity while aggregating; see growTowards.
  private var bufferCapacity: Int             = 0
  // Budget left for throwing away an unconsumed request body; see discardRemainingBody.
  private var discardableBytes: Long          = 0L
  private var previousAutoRead: Boolean       = false
  private var readingDone: Boolean            = false
  private var ctx: ChannelHandlerContext      = _
  private var timeoutTask: ScheduledFuture[_] = _

  private def result(buffer: mutable.ArrayBuilder.ofByte): Chunk[Byte] = {
    val arr = buffer.result()
    Chunk.ByteArray(arr, 0, arr.length)
  }

  private[zio] def connect(callback: UnsafeAsync): Unit = {
    val buffer0 = buffer // Avoid reading it from the heap in the synchronized block
    this.synchronized {
      state match {
        case State.Buffering =>
          state = State.Direct(callback)

          if (readingDone) {
            callback(result(buffer0), isLast = true)
          } else if (ctx.channel().isOpen) {
            callback match {
              case UnsafeAsync.Aggregating(bufSize, _) =>
                buffer.sizeHint(bufSize)
                bufferCapacity = math.max(bufSize, bufferedBytes)
              case cb                                  => cb(result(buffer0), isLast = false)
            }

            // Schedule timeout task if configured
            createTimeOutTask()

            ctx.read(): Unit
          } else {
            // Channel is already closed - fail immediately with appropriate error
            callback.fail(
              new IOException(
                "Server closed connection before sending complete response body",
              ),
            )
          }
        case _               =>
          callback.fail(new IllegalStateException("Cannot connect twice"))
      }
    }
  }

  /**
   * Reads and throws away whatever is left of the request body, so that the
   * connection can be used for the next request.
   *
   * Called when a response has been written while this reader is still in the
   * pipeline, which means the body was never consumed or was only consumed in
   * part. Reading stops in that situation - `handlerAdded` disables `autoRead`
   * and the only calls to `ctx.read()` come from a consumer asking for the next
   * chunk - so without this the connection stays open but is never read from
   * again, and the next request the client sends over it is silently dropped.
   *
   * HTTP/1.1 gives a server no way to ask a client to stop sending, so the only
   * two correct options once a response has been sent early are to read the
   * rest and discard it, or to close the connection. This discards up to
   * `maxDiscardedBytes`, and beyond that closes the connection with a
   * [[LingeringClose]], so that the response still arrives in full.
   *
   * Only a body that nobody reads on any more is taken over: one that was never
   * asked for, or one streamed to a consumer that stopped pulling. A consumer
   * that reads on by itself - a response body written from this request body,
   * for one - may still be at work, and does not leave the connection unread
   * anyway.
   *
   * Must be called after the response has been handed to the channel. The
   * switch to discarding is made on the event loop, behind the writes of that
   * response, so that a close cannot overtake them.
   *
   * A client that goes quiet half way holds on to the connection exactly as an
   * idle keep-alive connection would: until `Server.Config.idleTimeout`, if one
   * is set. The server's body reader has no read timeout of its own.
   */
  private[zio] def discardRemainingBody(maxDiscardedBytes: Long): Unit =
    onEventLoop(startDiscarding(maxDiscardedBytes))

  private def startDiscarding(maxDiscardedBytes: Long): Unit =
    self.synchronized {
      val readingStalled = state match {
        case State.Buffering | State.Direct(_: UnsafeAsync.Streaming) => true
        case _                                                        => false
      }
      if (readingStalled && !readingDone && ctx.channel().isOpen) {
        buffer.clear()
        bufferedBytes = 0
        discardableBytes = maxDiscardedBytes
        state = State.Discarding
        ctx.read(): Unit
      }
    }

  private def onEventLoop(task: => Unit): Unit =
    if (ctx.executor().inEventLoop()) task
    else ctx.executor().execute(() => task)

  override def handlerAdded(ctx: ChannelHandlerContext): Unit = {
    previousAutoRead = ctx.channel().config().isAutoRead
    ctx.channel().config().setAutoRead(false)
    this.ctx = ctx
  }

  override def handlerRemoved(ctx: ChannelHandlerContext): Unit = {
    val _ = ctx.channel().config().setAutoRead(previousAutoRead)
    cancelTimeoutTask()
  }

  protected def onLastMessage(): Unit = ()

  override def channelRead0(
    ctx: ChannelHandlerContext,
    msg: HttpContent,
  ): Unit = {
    val buffer0 = buffer // Avoid reading it from the heap in the synchronized block

    self.synchronized {
      val isLast  = msg.isInstanceOf[LastHttpContent]
      // A discarded chunk is only ever counted, so its bytes are copied out of the ByteBuf lazily.
      def content = ByteBufUtil.getBytes(msg.content())

      // Cancel timeout task since we received data
      if (isLast) {
        readingDone = true
        ctx.channel().pipeline().remove(this)
        onLastMessage()
      }

      val readMore =
        state match {
          case State.Discarding                                           =>
            // The consumer is gone; read on until the body ends so that the connection stays usable,
            // and give up on the connection if the client turns out to be sending more than we are
            // willing to throw away. A body that has arrived in full leaves the connection clean,
            // however large it was.
            discardableBytes -= msg.content().readableBytes()
            if (discardableBytes < 0 && !isLast) {
              LingeringClose(ctx.channel())
              false
            } else !isLast
          case State.Buffering                                            =>
            // `connect` method hasn't been called yet, add all incoming content to the buffer.
            // Cap the pre-connect buffer to avoid unbounded heap growth when a fast producer
            // outpaces a slow-to-start consumer (see issue #3173).
            val bytes = content
            buffer0.addAll(bytes)
            bufferedBytes += bytes.length
            bufferedBytes < maxPreConnectBufferSize
          case State.Direct(callback) if isLast && buffer0.knownSize == 0 =>
            // Buffer is empty, we can just use the array directly
            callback(Chunk.fromArray(content), isLast = true)
            false
          case State.Direct(callback: UnsafeAsync.Aggregating)            =>
            // We're aggregating the full response, only call the callback on the last message
            val bytes = content
            bufferedBytes += bytes.length
            growTowards(callback.knownContentLength, bufferedBytes)
            buffer0.addAll(bytes)
            if (isLast) callback(result(buffer0), isLast = true)
            !isLast
          case State.Direct(callback: UnsafeAsync.Streaming)              =>
            // We're streaming, emit chunks as they come
            callback(Chunk.fromArray(content), isLast)
            // ctx.read will be called when the chunk is consumed
            false
          case State.Direct(callback)                                     =>
            // We're streaming, emit chunks as they come
            callback(Chunk.fromArray(content), isLast)
            !isLast
        }

      // Reschedule timeout for next chunk if not the last message
      if (readMore && !isLast) createTimeOutTask()

      if (readMore) ctx.read(): Unit
    }
  }

  // Grows `buffer` towards the content length, by at most `MaxGrowthFactor` at once, so that a body that
  // matches it fills the buffer exactly and `result` needs no copy. Past it, `ArrayBuilder` grows on its own.
  private def growTowards(knownContentLength: Option[Long], size: Int): Unit =
    knownContentLength match {
      case Some(contentLength) =>
        val capacity = nextCapacity(bufferCapacity, size, contentLength)
        if (capacity != bufferCapacity) {
          bufferCapacity = capacity
          buffer.sizeHint(capacity)
        }
      case None                =>
    }

  private def createTimeOutTask(): Unit = {
    timeoutMillis.foreach { timeoutMillis =>
      timeoutTask = ctx
        .channel()
        .eventLoop()
        .schedule(
          new Runnable {
            override def run(): Unit = {
              self.synchronized {
                state match {
                  case State.Direct(cb) if !readingDone =>
                    cb.fail(
                      new IOException(
                        s"Body read timeout: server stopped sending data after ${timeoutMillis}ms",
                      ),
                    )
                    readingDone = true
                    if (ctx.channel().isOpen) {
                      ctx.channel().close(): Unit
                    }
                  case _                                => // Already completed or not connected
                }
              }
            }
          },
          timeoutMillis,
          TimeUnit.MILLISECONDS,
        )
    }
  }

  private def cancelTimeoutTask(): Unit =
    if (timeoutTask != null) {
      timeoutTask.cancel(false)
      timeoutTask = null
    }

  override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit = {
    self.synchronized {
      cancelTimeoutTask()
      state match {
        case State.Buffering        =>
        case State.Discarding       =>
        case State.Direct(callback) =>
          callback.fail(cause)
      }
    }
    super.exceptionCaught(ctx, cause)
  }

  override def channelInactive(ctx: ChannelHandlerContext): Unit = {
    this.synchronized {
      cancelTimeoutTask()

      state match {
        case State.Buffering                        =>
        case State.Discarding                       =>
        case State.Direct(callback) if !readingDone =>
          // Step 4: Premature channel closure detection
          // This is the core issue from #2383 - server sent headers but closed before body completed
          // Provide a clear, actionable error message
          callback.fail(
            new IOException(
              "Server closed connection before sending complete response body. " +
                "This may indicate a broken server, network issue, or server-side timeout.",
            ),
          )
        case _                                      =>
        // Reading already done - this is a normal close after completion
      }
    }
    ctx.fireChannelInactive(): Unit
  }
}

private[netty] object AsyncBodyReader {

  /**
   * Default cap on bytes that may be buffered before the consumer calls
   * `connect`. Once the buffer reaches this size we stop calling `ctx.read()`,
   * relying on Netty's TCP back-pressure until the consumer drains the buffer.
   */
  final val DefaultMaxPreConnectBufferSize: Int = 64 * 1024

  /**
   * How much an aggregating buffer may grow at once towards the content length,
   * so that a peer that announces more than it sends makes us allocate no more
   * than this many times what it sent.
   */
  private final val MaxGrowthFactor = 4L

  // The largest array most JVMs can allocate, the limit Scala's own collections use.
  private final val MaxArraySize = Int.MaxValue - 8

  /**
   * The capacity an aggregating buffer of `capacity` needs to hold `size`
   * bytes: at most `MaxGrowthFactor` times `capacity`, never past
   * `contentLength`, and unchanged once `size` exceeds `contentLength` or the
   * next capacity would not fit in an array.
   */
  private[netty] def nextCapacity(capacity: Int, size: Int, contentLength: Long): Int =
    if (size > capacity && size <= contentLength) {
      val next = math.min(math.max(capacity * MaxGrowthFactor, size.toLong), contentLength)
      if (next > MaxArraySize) capacity else next.toInt
    } else capacity

  sealed trait State

  object State {
    case object Buffering extends State

    final case class Direct(callback: UnsafeAsync) extends State

    /**
     * The consumer is gone and whatever is left of the body is read and thrown
     * away, so that the connection is left in a state where the next request on
     * it can be read.
     */
    case object Discarding extends State
  }

  // For Scala 2.12. In Scala 2.13+, the methods directly implemented on ArrayBuilder[Byte] are selected over syntax.
  private implicit class ByteArrayBuilderOps[A](private val self: mutable.ArrayBuilder[Byte]) extends AnyVal {
    def addAll(as: Array[Byte]): Unit = self ++= as
    def knownSize: Int                = -1
  }
}
