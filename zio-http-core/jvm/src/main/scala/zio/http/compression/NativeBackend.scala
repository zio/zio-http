/*
 * Copyright 2026 the ZIO HTTP contributors.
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
package zio.http.compression

import java.lang.foreign.{Arena, FunctionDescriptor, Linker, MemorySegment, SymbolLookup, ValueLayout}
import java.lang.invoke.MethodHandle
import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NonFatal

import zio.http.{Coding, CompressionAlgorithm, DecompressionConfig}

private[http] final class NativeHandles(
  val create: MethodHandle,
  val reset: MethodHandle,
  val destroy: MethodHandle,
  val step: MethodHandle,
  val lastError: MethodHandle,
  val errorString: MethodHandle,
) {
  def message(code: Int): String =
    try {
      val ptr = errorString.invokeWithArguments(Integer.valueOf(code)).asInstanceOf[MemorySegment]
      if (ptr == null || ptr.address() == 0L) s"native codec error $code"
      else ptr.reinterpret(512L).getString(0L)
    } catch {
      case NonFatal(_) => s"native codec error $code"
    }
}

private[http] object NativeLibrary {
  private val LinkerInstance = Linker.nativeLinker()

  def load(): NativeHandles = {
    val path                                = findLibrary().getOrElse(
      throw new UnsatisfiedLinkError(
        "libziohttp_compress not found; set -Dzio.http.compression.native.path, " +
          "ZIO_HTTP_COMPRESSION_NATIVE_PATH, or package the native library under /native/<platform>/",
      ),
    )
    val lookup                              = SymbolLookup.libraryLookup(path.toAbsolutePath, Arena.global())
    def symbol(name: String): MemorySegment =
      lookup.find(name).orElseThrow(() => new UnsatisfiedLinkError(s"missing native symbol: $name"))

    val address = ValueLayout.ADDRESS
    val int     = ValueLayout.JAVA_INT
    val long    = ValueLayout.JAVA_LONG

    val create      = LinkerInstance.downcallHandle(
      symbol("zcc_create"),
      FunctionDescriptor.of(address, int, int, int, int, int, address),
    )
    val reset       = LinkerInstance.downcallHandle(symbol("zcc_reset"), FunctionDescriptor.of(int, address))
    val destroy     = LinkerInstance.downcallHandle(symbol("zcc_destroy"), FunctionDescriptor.ofVoid(address))
    val step        = LinkerInstance.downcallHandle(
      symbol("zcc_step"),
      FunctionDescriptor.of(int, address, address, long, address, long, int, address),
    )
    val lastError   = LinkerInstance.downcallHandle(symbol("zcc_last_error"), FunctionDescriptor.of(int))
    val errorString = LinkerInstance.downcallHandle(symbol("zcc_error_string"), FunctionDescriptor.of(address, int))
    new NativeHandles(create, reset, destroy, step, lastError, errorString)
  }

  private def findLibrary(): Option[Path] = {
    val fileName   = libraryFileName
    val platform   = platformName
    val candidates = Vector(
      Option(System.getProperty("zio.http.compression.native.path")).map(Paths.get(_)),
      Option(System.getenv("ZIO_HTTP_COMPRESSION_NATIVE_PATH")).map(Paths.get(_)),
    ).flatten.filter(p => p.toString.nonEmpty)
    candidates.find(p => Files.isRegularFile(p)).orElse(extractResource(platform, fileName))
  }

  private def extractResource(platform: String, fileName: String): Option[Path] = {
    val resource = s"/native/$platform/$fileName"
    Option(getClass.getResourceAsStream(resource)).map { in =>
      try {
        val dir    = Files.createTempDirectory("ziohttp-compress-native")
        val target = dir.resolve(fileName)
        Files.copy(in, target)
        // deleteOnExit runs in reverse registration order: register the
        // directory first so the extracted file is removed before it.
        dir.toFile.deleteOnExit()
        target.toFile.deleteOnExit()
        target
      } finally in.close()
    }
  }

  private def platformName: String = {
    val os       = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
    val arch     = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT)
    val osName   =
      if (os.contains("win")) "windows"
      else if (os.contains("mac") || os.contains("darwin")) "darwin"
      else "linux"
    val archName =
      if (arch.contains("aarch64") || arch.contains("arm64")) "aarch64"
      else if (arch.contains("amd64") || arch.contains("x86_64")) "x86_64"
      else arch
    s"$osName-$archName"
  }

  private def libraryFileName: String = {
    val os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
    if (os.contains("win")) "ziohttp_compress.dll"
    else if (os.contains("mac") || os.contains("darwin")) "libziohttp_compress.dylib"
    else "libziohttp_compress.so"
  }
}

private[http] final case class NativeSessionKey(codec: Int, mode: Int, level: Int, p1: Int, p2: Int)

private[http] final class NativeSession(
  val key: NativeSessionKey,
  handles: NativeHandles,
) {
  private val codec    = key.codec
  private val mode     = key.mode
  private val level    = key.level
  private val p1       = key.p1
  private val p2       = key.p2
  private val arena    = Arena.ofShared()
  private val errSeg   = arena.allocate(4L, 4L)
  private val inCap    = 64 * 1024
  private val outCap   = 64 * 1024
  private val inSeg    = arena.allocate(inCap.toLong, 1L)
  private val outSeg   = arena.allocate(outCap.toLong, 1L)
  private val resSeg   = arena.allocate(24L, 8L)
  private val scratch  = new Array[Byte](outCap)
  private var closed   = false
  private var encoding = mode == 0

  private val handle: MemorySegment = {
    errSeg.set(ValueLayout.JAVA_INT, 0L, 0)
    val h =
      try
        handles.create
          .invokeWithArguments(
            Integer.valueOf(codec),
            Integer.valueOf(mode),
            Integer.valueOf(level),
            Integer.valueOf(p1),
            Integer.valueOf(p2),
            errSeg,
          )
          .asInstanceOf[MemorySegment]
      catch {
        case NonFatal(e) =>
          arena.close()
          throw new IllegalStateException("native compression create failed", e)
      }
    if (h == null || h.address() == 0L) {
      val err = errSeg.get(ValueLayout.JAVA_INT, 0L)
      arena.close()
      throw new IllegalStateException(s"native compression create failed: ${handles.message(err)} ($err)")
    }
    h
  }

  private var lastFlags: Int    = 0
  private var lastConsumed: Int = 0
  private var lastProduced: Int = 0
  private var lastError: Int    = 0

  private def invokeStep(inLen: Int, op: Int): Unit = {
    resSeg.set(ValueLayout.JAVA_LONG, 0L, 0L)
    resSeg.set(ValueLayout.JAVA_LONG, 8L, 0L)
    resSeg.set(ValueLayout.JAVA_INT, 16L, 0)
    lastFlags =
      try
        handles.step
          .invokeWithArguments(
            handle,
            inSeg,
            java.lang.Long.valueOf(inLen.toLong),
            outSeg,
            java.lang.Long.valueOf(outCap.toLong),
            Integer.valueOf(op),
            resSeg,
          )
          .asInstanceOf[Integer]
          .intValue
      catch {
        case NonFatal(e) =>
          throw new CompressionFormatException("native compression call failed: " + Option(e.getMessage).getOrElse(""))
      }
    lastConsumed = resSeg.get(ValueLayout.JAVA_LONG, 0L).toInt
    lastProduced = resSeg.get(ValueLayout.JAVA_LONG, 8L).toInt
    lastError = resSeg.get(ValueLayout.JAVA_INT, 16L)
  }

  private def fail(): Nothing =
    throw new CompressionFormatException(
      "native " + (if (encoding) "compression" else "decompression") +
        " failed: " + handles.message(lastError) + " (" + lastError + ")",
    )

  private def copyIn(input: Array[Byte], off: Int, len: Int): Unit =
    if (len > 0) MemorySegment.copy(input, off, inSeg, ValueLayout.JAVA_BYTE, 0L, len)

  private def emit(sink: ByteSink): Unit =
    if (lastProduced > 0) {
      MemorySegment.copy(outSeg, ValueLayout.JAVA_BYTE, 0L, scratch, 0, lastProduced)
      sink.write(scratch, 0, lastProduced)
    }

  private def stalled(): Nothing =
    throw new CompressionFormatException("Compressed stream stalled")

  def encode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit = {
    var remaining = len
    var localOff  = off
    var done      = false
    while (!done) {
      val slice    = math.min(remaining, inCap)
      if (slice > 0) copyIn(input, localOff, slice)
      invokeStep(slice, 0)
      if ((lastFlags & NativeFlags.Error) != 0) fail()
      emit(sink)
      val consumed = lastConsumed
      if (consumed < 0 || consumed > slice) stalled()
      localOff += consumed
      remaining -= consumed
      val flags    = lastFlags
      if ((flags & NativeFlags.Finished) != 0) {
        if (remaining > 0) stalled()
        done = true
      } else if ((flags & NativeFlags.OutputFull) != 0) {
        if (consumed == 0 && lastProduced == 0) stalled()
        // drain with zero input if all input was already supplied
      } else if ((flags & NativeFlags.NeedsInput) != 0) {
        if (remaining == 0) done = true
        else if (consumed == 0 && lastProduced == 0) stalled()
      } else stalled()
    }
  }

  def finishEncode(sink: ByteSink): Unit = {
    var done = false
    while (!done) {
      invokeStep(0, 1)
      if ((lastFlags & NativeFlags.Error) != 0) fail()
      emit(sink)
      if ((lastFlags & NativeFlags.Finished) != 0) done = true
      else if ((lastFlags & NativeFlags.OutputFull) != 0) {
        if (lastProduced == 0) stalled()
      } else if ((lastFlags & NativeFlags.NeedsInput) != 0) stalled()
      else stalled()
    }
  }

  def decode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Int = {
    var remaining     = len
    var localOff      = off
    var finished      = false
    var done          = false
    var totalConsumed = 0
    while (!done) {
      val slice    = math.min(remaining, inCap)
      if (slice > 0) copyIn(input, localOff, slice)
      invokeStep(slice, 0)
      if ((lastFlags & NativeFlags.Error) != 0) fail()
      emit(sink)
      val consumed = lastConsumed
      if (consumed < 0 || consumed > slice) stalled()
      localOff += consumed
      remaining -= consumed
      totalConsumed += consumed
      val flags    = lastFlags
      if ((flags & NativeFlags.Finished) != 0) {
        finished = true
        done = true
      } else if ((flags & NativeFlags.OutputFull) != 0) {
        if (consumed == 0 && lastProduced == 0) stalled()
      } else if ((flags & NativeFlags.NeedsInput) != 0) {
        if (remaining == 0) done = true
        else if (consumed == 0 && lastProduced == 0) stalled()
      } else stalled()
    }
    if (finished) finishedFlag = true
    totalConsumed
  }

  private var finishedFlag = false

  def isFinished: Boolean = finishedFlag

  def finishDecode(): Unit =
    if (!finishedFlag) throw new CompressionFormatException("Truncated compressed stream")

  def reset(): Boolean =
    try {
      val result = handles.reset.invokeWithArguments(handle).asInstanceOf[Integer].intValue
      if (result == 0) {
        finishedFlag = false
        true
      } else false
    } catch {
      case NonFatal(_) => false
    }

  def close(): Unit =
    if (!closed) {
      closed = true
      try handles.destroy.invokeWithArguments(handle)
      catch { case NonFatal(_) => () }
      try arena.close()
      catch { case NonFatal(_) => () }
    }
}

/**
 * Bounded pool of native codec sessions. A session owns its native context,
 * direct input/output segments, and scratch array; restoring it with
 * `zcc_reset` avoids reallocating all of that per response/stage. Pooled
 * sessions remain exclusively owned by one stream between acquire and release.
 */
private[http] object NativeSessionPool {
  private val MaxPooled = 64
  private val pools     = new ConcurrentHashMap[NativeSessionKey, ConcurrentLinkedQueue[NativeSession]]()
  private val pooled    = new AtomicInteger(0)

  def acquire(handles: NativeHandles, key: NativeSessionKey): NativeSession = {
    val queue = pools.computeIfAbsent(key, _ => new ConcurrentLinkedQueue[NativeSession]())
    val found = queue.poll()
    if (found ne null) {
      pooled.decrementAndGet()
      found
    } else new NativeSession(key, handles)
  }

  def release(session: NativeSession): Unit = {
    if (session.reset()) {
      if (pooled.incrementAndGet() <= MaxPooled) {
        pools.computeIfAbsent(session.key, _ => new ConcurrentLinkedQueue[NativeSession]()).offer(session)
        return
      } else pooled.decrementAndGet()
    }
    session.close()
  }
}

private[http] object NativeFlags {
  val NeedsInput: Int = 1
  val OutputFull: Int = 2
  val Finished: Int   = 4
  val Error: Int      = 8
}

private[http] final class NativeRawEncoder(handles: NativeHandles, algorithm: CompressionAlgorithm) extends RawEncoder {
  private val (codec, level, p1, p2) = algorithm match {
    case CompressionAlgorithm.Gzip(level)                   => (0, level, 0, 0)
    case CompressionAlgorithm.Deflate(level)                => (0, level, 0, 0)
    case CompressionAlgorithm.Brotli(quality, window, mode) => (1, quality, window, mode.value)
    // ZStd levels above 20 default to windows > 32 MiB in streaming mode. Cap the
    // encoder window to the default decoder window so every valid level round-trips
    // with default decompression settings.
    case CompressionAlgorithm.Zstd(level)                   =>
      (2, level, DecompressionConfig.default.zstdWindowLogMax, 0)
  }
  private val session                = NativeSessionPool.acquire(handles, NativeSessionKey(codec, 0, level, p1, p2))
  private val released               = new AtomicBoolean(false)

  def encode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Unit =
    if (len > 0) session.encode(input, off, len, sink)
  def finish(sink: ByteSink): Unit                                         = session.finishEncode(sink)
  def close(): Unit                                                        =
    if (released.compareAndSet(false, true)) NativeSessionPool.release(session)
}

private[http] final class NativeRawDecoder(handles: NativeHandles, coding: Coding, zstdWindowLogMax: Int)
    extends RawDecoder {
  private val codec    = coding match {
    case Coding.Gzip | Coding.Deflate => 0
    case Coding.Brotli                => 1
    case Coding.Zstd                  => 2
  }
  private val p1       = if (coding == Coding.Zstd) zstdWindowLogMax else 0
  private val session  = NativeSessionPool.acquire(handles, NativeSessionKey(codec, 1, 0, p1, 0))
  private val released = new AtomicBoolean(false)

  def decode(input: Array[Byte], off: Int, len: Int, sink: ByteSink): Int =
    if (len <= 0) 0 else session.decode(input, off, len, sink)
  def isFinished: Boolean                                                 = session.isFinished
  def finish(): Unit                                                      = session.finishDecode()
  def close(): Unit                                                       =
    if (released.compareAndSet(false, true)) NativeSessionPool.release(session)
}

private[http] object NativeBackend extends CompressionBackend {
  private val loaded: Either[Throwable, NativeHandles] =
    try Right(NativeLibrary.load())
    catch {
      case error: LinkageError => Left(error)
      case NonFatal(error)     => Left(error)
    }

  def available: Boolean = loaded.isRight

  def unavailability: Option[Throwable] = loaded.left.toOption

  val id: String = "native"

  def supports(coding: Coding): Boolean = available && Coding.all.contains(coding)

  def newEncoder(algorithm: CompressionAlgorithm): RawEncoder =
    loaded match {
      case Right(handles) => new NativeRawEncoder(handles, algorithm)
      case Left(error)    => throw new UnsupportedOperationException("native compression backend unavailable", error)
    }

  def newDecoder(coding: Coding, zstdWindowLogMax: Int): RawDecoder =
    loaded match {
      case Right(handles) => new NativeRawDecoder(handles, coding, zstdWindowLogMax)
      case Left(error)    => throw new UnsupportedOperationException("native compression backend unavailable", error)
    }

  def checksums: ChecksumProvider = JdkChecksumProvider
}
