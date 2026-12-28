package zio.blocks.streams

import zio.blocks.streams.io.Reader

/**
 * Internal JVM adapter from a body stream to a blocking [[Reader]].
 *
 * Uses the streams library's blocking compiler instead of materializing the
 * stream: pulls stay chunk-granular and bounded by whatever buffer the caller
 * reads into, and closing the reader runs the stream's finalizers.
 */
private[zio] object BodyStreamSupport {

  def blockingReader[A](stream: Stream[Nothing, A]): Reader.SyncReader[A] =
    Sink.toSyncReader(Stream.compileForBlocking(stream))
}
