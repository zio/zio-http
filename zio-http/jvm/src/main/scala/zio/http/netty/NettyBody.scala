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

import java.nio.charset.Charset

import zio._
import zio.stacktracer.TracingImplicits.disableAutoTrace

import zio.stream.{Take, ZChannel, ZStream}

import zio.http.Body.UnsafeBytes
import zio.http.{Body, Header}

import io.netty.buffer.{ByteBuf, ByteBufUtil}
import io.netty.util.AsciiString

/**
 * Creates [[zio.http.Body]] values from Netty types: `AsciiString`, a
 * `CharSequence` with a charset, and streams of `ByteBuf`s.
 */
object NettyBody {

  /**
   * Helper to create Body from AsciiString
   */
  def fromAsciiString(asciiString: AsciiString): Body = AsciiStringBody(asciiString)

  private[zio] def fromAsync(
    unsafeAsync: UnsafeAsync => Unit,
    knownContentLength: Option[Long],
    contentTypeHeader: Option[Header.ContentType] = None,
    readMore: () => Unit = () => (),
  ): Body = {
    AsyncBody(
      unsafeAsync,
      knownContentLength,
      contentTypeHeader.map(Body.ContentType.fromHeader),
      readMore,
    )
  }

  /**
   * Helper to create Body from ByteBuf
   */
  private[zio] def fromByteBuf(byteBuf: ByteBuf, contentTypeHeader: Option[Header.ContentType]): Body = {
    if (byteBuf.readableBytes() == 0) Body.EmptyBody
    else {
      Body.ArrayBody(ByteBufUtil.getBytes(byteBuf), contentTypeHeader.map(Body.ContentType.fromHeader))
    }
  }

  /**
   * A body streamed as Netty `ByteBuf`s that the server/client writes to the
   * channel AS-IS — no copy into a byte array, no re-wrapping. Each claimed
   * buffer becomes one HTTP chunk (chunked transfer encoding).
   *
   * The stream emits plain values (`A`, e.g. tickets into a producer-owned
   * registry), NOT buffers: the writer calls `claim` for each element in the
   * same synchronous step that hands the buffer to Netty, so there is no
   * interruption point between taking ownership of a buffer and writing it.
   * `claim` returns the buffer at most once (None if it was already released by
   * its producer); a claimed buffer is released by Netty after the socket write
   * (or on write failure). Elements never claimed — the stream was interrupted
   * or failed — stay owned by the producer, which must release them.
   *
   * Reading this body in-process (`asStream`/`asChunk`, e.g. in tests) claims
   * each buffer, copies it to the heap and releases it.
   */
  def fromByteBufStream[A](
    stream: ZStream[Any, Throwable, A],
    contentTypeHeader: Option[Header.ContentType] = None,
  )(claim: A => Option[ByteBuf]): Body =
    ByteBufStreamBody(stream, claim, contentTypeHeader.map(Body.ContentType.fromHeader))

  /**
   * Creates a body from the characters of `charSequence` encoded with
   * `charset`; a character that `charset` cannot encode becomes `?`. The body
   * knows its content length (the number of encoded bytes) and has no content
   * type.
   */
  def fromCharSequence(charSequence: CharSequence, charset: Charset): Body =
    fromAsciiString(new AsciiString(charSequence, charset))

  private[zio] final case class AsciiStringBody(
    asciiString: AsciiString,
    override val contentType: Option[Body.ContentType] = None,
  ) extends UnsafeBytes {

    override def asArray(implicit trace: Trace): Task[Array[Byte]] = ZIO.succeed(asciiString.array())

    override def isComplete: Boolean = true

    override def isEmpty: Boolean = asciiString.isEmpty()

    override def asChunk(implicit trace: Trace): Task[Chunk[Byte]] =
      ZIO.succeed(Chunk.fromArray(asciiString.array()))

    override def asStream(implicit trace: Trace): ZStream[Any, Throwable, Byte] =
      ZStream.unwrap(asChunk.map(ZStream.fromChunk(_)))

    override def toString: String = s"Body.fromAsciiString($asciiString)"

    private[zio] override def unsafeAsArray(implicit unsafe: Unsafe): Array[Byte] = asciiString.array()

    override def contentType(newContentType: Body.ContentType): Body = copy(contentType = Some(newContentType))

    override def knownContentLength: Option[Long] = Some(asciiString.length().toLong)

    override def materializedContent: Option[Chunk[Byte]] = Some(Chunk.fromArray(asciiString.toByteArray))
  }

  private[zio] final case class ByteBufStreamBody[A](
    stream: ZStream[Any, Throwable, A],
    claim: A => Option[ByteBuf],
    override val contentType: Option[Body.ContentType] = None,
  ) extends Body {

    override def asArray(implicit trace: Trace): Task[Array[Byte]] = asChunk.map(_.toArray)

    override def asChunk(implicit trace: Trace): Task[Chunk[Byte]] = asStream.runCollect

    // Claim, copy out and release each buffer in one synchronous step, so no claimed buffer is left unreleased.
    override def asStream(implicit trace: Trace): ZStream[Any, Throwable, Byte] =
      stream.mapChunks(_.flatMap { a =>
        claim(a).fold(Chunk.empty[Byte]) { buf =>
          val bytes = Chunk.fromArray(ByteBufUtil.getBytes(buf))
          buf.release()
          bytes
        }
      })

    override def isComplete: Boolean = false

    override def isEmpty: Boolean = false

    override def knownContentLength: Option[Long] = None

    override def toString: String = s"ByteBufStreamBody($stream)"

    override def contentType(newContentType: Body.ContentType): Body = copy(contentType = Some(newContentType))

    override def materializedContent: Option[Chunk[Byte]] = None
  }

  private[zio] final case class AsyncBody(
    unsafeAsync: UnsafeAsync => Unit,
    knownContentLength: Option[Long],
    override val contentType: Option[Body.ContentType] = None,
    nettyRead: () => Unit,
  ) extends Body {

    override def asArray(implicit trace: Trace): Task[Array[Byte]] = asChunk.map {
      case b: Chunk.ByteArray => b.array
      case other              => other.toArray
    }

    override def asChunk(implicit trace: Trace): Task[Chunk[Byte]] =
      ZIO.async { cb =>
        try {
          // Cap at 100kB as a precaution in case the server sends an invalid content length;
          // AsyncBodyReader grows the buffer towards it as the body arrives.
          unsafeAsync(UnsafeAsync.Aggregating(bufferSize(1024 * 100), knownContentLength)(cb))
        } catch {
          case e: Throwable => cb(ZIO.fail(e))
        }
      }

    override def asStream(implicit trace: Trace): ZStream[Any, Throwable, Byte] = {
      asyncUnboundedStream[Any, Throwable, Byte](
        emit =>
          try {
            unsafeAsync(new UnsafeAsync.Streaming(emit))
          } catch {
            case e: Throwable => emit(ZIO.fail(Option(e)))
          },
        ZIO.succeed(nettyRead()),
      )
    }

    // The exact content length, so that a buffer that fills up needs no copy to be handed over
    private[this] def bufferSize(maxSize: Int): Int =
      math.min(knownContentLength.getOrElse(4096L), maxSize.toLong).toInt

    override def isComplete: Boolean = false

    override def isEmpty: Boolean = false

    override def toString: String = s"AsyncBody($unsafeAsync)"

    override def contentType(newContentType: Body.ContentType): Body = copy(contentType = Some(newContentType))

    override def materializedContent: Option[Chunk[Byte]] = None
  }

  /**
   * Code ported from zio.stream to use an unbounded queue On top of that the
   * nettyRead() function is added. It is used to call netty ctx.read() when the
   * queue is empty
   */
  private def asyncUnboundedStream[R, E, A](
    register: ZStream.Emit[R, E, A, Unit] => Unit,
    nettyRead: UIO[Unit],
  )(implicit trace: Trace): ZStream[R, E, A] =
    ZStream.unwrapScoped[R](for {
      queue   <- ZIO.acquireRelease(Queue.unbounded[Take[E, A]])(_.shutdown)
      runtime <- ZIO.runtime[R]
    } yield {
      val maybeRead = ZChannel.fromZIO(nettyRead.whenZIODiscard(queue.isEmpty))
      val rtm       = runtime.unsafe
      register { k =>
        try {
          rtm
            .run(Take.fromPull(k).flatMap(queue.offer))(trace, Unsafe)
            .getOrThrowFiberFailure()(Unsafe)
          ()
        } catch {
          case FiberFailure(c) if c.isInterrupted =>
        }
      }

      lazy val loop: ZChannel[Any, Any, Any, Any, E, Chunk[A], Unit] =
        ZChannel.unwrap(
          queue.take
            .flatMap(_.exit)
            .fold(
              maybeError =>
                ZChannel.fromZIO(queue.shutdown) *>
                  maybeError.fold[ZChannel[Any, Any, Any, Any, E, Chunk[A], Unit]](ZChannel.unit)(ZChannel.fail(_)),
              a => ZChannel.write(a) *> maybeRead *> loop,
            ),
        )

      ZStream.fromChannel(loop)
    })

  private[zio] trait UnsafeAsync {

    /**
     * Receives the next chunk of the body; `isLast` is `true` for the last
     * chunk.
     */
    def apply(message: Chunk[Byte], isLast: Boolean): Unit

    /** Receives the error that ended reading the body. */
    def fail(cause: Throwable): Unit
  }

  private[zio] object UnsafeAsync {
    private val FailNone = Exit.fail(None)

    final case class Aggregating(bufferInitialSize: Int, knownContentLength: Option[Long])(
      callback: Task[Chunk[Byte]] => Unit,
    )(implicit trace: Trace)
        extends UnsafeAsync {

      def apply(message: Chunk[Byte], isLast: Boolean): Unit = {
        assert(isLast)
        callback(Exit.succeed(message))
      }

      def fail(cause: Throwable): Unit =
        callback(ZIO.fail(cause))
    }

    final class Streaming(emit: ZStream.Emit[Any, Throwable, Byte, Unit])(implicit trace: Trace) extends UnsafeAsync {
      def apply(message: Chunk[Byte], isLast: Boolean): Unit = {
        if (message.nonEmpty) emit(Exit.succeed(message))
        if (isLast) emit(FailNone)
      }

      def fail(cause: Throwable): Unit =
        emit(ZIO.fail(Some(cause)))
    }
  }
}
