package zio.http

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

import zio.blocks.chunk.Chunk
import zio.http.h2.FrameCodec
import zio.http.h2.H2Error
import zio.http.h2.H2Frame
import zio.http.h2.H2Frame._
import zio.http.h2.Setting
import zio.http.h2.hpack.HeaderField
import zio.http.h2.hpack.Hpack

import scala.util.control.NonFatal

/**
 * Pre-request H2 handshake failure (preface write, client SETTINGS, or waiting
 * for the server SETTINGS) before any request HEADERS/DATA was committed.
 * Callers may use this typed boundary to decide whether an HTTP/1.1 fallback is
 * safe; failures after request commit are never wrapped in this type.
 */
private[http] final class H2HandshakeException(message: String, cause: Throwable) extends IOException(message, cause) {
  def this(message: String) = this(message, null)
}

/**
 * Single-request HTTP/2 wire exchange over an already-connected byte stream.
 *
 * Speaks client prior-knowledge (`PRI * HTTP/2.0` preface + SETTINGS
 * advertising `ENABLE_PUSH=0`, RFC 9113 section 3.4) on cleartext sockets and
 * the exact same frame sequence on TLS sockets that already negotiated `h2` via
 * ALPN. Frame encoding/decoding and HPACK are reused from h2-codec
 * (`FrameCodec`, `Hpack`) - never reimplemented here.
 *
 * One request per connection. Request bodies stream from their body pull cursor
 * (the `knownChunk` fast path slices in place; streaming bodies are pulled one
 * frame at a time), and frames that arrive during upload are demultiplexed:
 * control frames are handled, response frames are buffered for the response
 * reader, and RST_STREAM/GOAWAY abort the upload. Seams remain fixed stream id
 * (`StreamId`), one `execute` per socket in [[LoomH2ClientDriver]], and
 * [[PoolConfig]] for the pooled leg.
 */
private[http] object H2WireClient {

  private val Preface: Array[Byte]   = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
  private val StreamId: Int          = 1
  private val DefaultMaxFrame: Int   = 16384
  private val DefaultSendWindow: Int = 65535
  private val ConnectionStream: Int  = 0
  private val MaxHeaderBytes: Int    = 65536

  /**
   * Default response-body cap, sourced from [[ClientConfig]] so every client
   * leg enforces the same bound. Callers with a config pass
   * `config.maxResponseBodySize` explicitly via [[execute]].
   */
  private val MaxBodyBytes: Long             = ClientConfig.DefaultMaxResponseBodySize
  private val ConnectionHeaders: Set[String] =
    Set("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")

  /**
   * Runs one request/response exchange. `scheme`/`authority`/`target` feed the
   * `:scheme` / `:authority` / `:path` pseudo-headers; everything else comes
   * from `request`. Throws [[IOException]] (including
   * [[java.net.SocketTimeoutException]] when the socket read deadline fires) on
   * transport or protocol failure.
   */
  def execute(
    input: InputStream,
    output: OutputStream,
    request: Request,
    scheme: String,
    authority: String,
    target: String,
    maxBodyBytes: Long = MaxBodyBytes,
  ): Response = {
    val reader        = new FrameReader(input)
    val writeLock     = new Object
    val negotiated    =
      try {
        output.write(Preface)
        writeFrame(output, Settings(ack = false, List(Setting(Setting.ENABLE_PUSH, 0L))))
        output.flush()
        awaitServerSettings(reader, output)
      } catch {
        case handshake: H2HandshakeException => throw handshake
        case NonFatal(failure)               =>
          throw new H2HandshakeException(
            s"HTTP/2 handshake failed before request commit: ${failure.getMessage}",
            failure,
          )
      }
    val upload        = new BodyUpload(request.body)
    val pending       = new UploadResponseBuffer(StreamId, maxBodyBytes)
    val knownEmpty    = upload.knownEmpty
    val contentLength = upload.knownLength.filter(_ > 0L)
    val headerBlock   = Hpack.encode(
      pseudoHeaders(request, scheme, authority, target) ++ requestHeaders(request, contentLength),
    )

    writeLock.synchronized {
      writeFrame(output, Headers(StreamId, headerBlock, endStream = knownEmpty, endHeaders = true))
      output.flush()
    }

    val demux = new UploadDemux(
      streamId = StreamId,
      pending = pending,
      readRawFrame = () => reader.readFrame(),
      writeControl = frame => writeLock.synchronized { writeFrame(output, frame); output.flush() },
      onConnWindow = increment => negotiated.connSendWindow += increment,
      onStreamWindow = increment => negotiated.streamSendWindow += increment,
      onSettings = settings => applySettings(settings, negotiated),
      markDead = () => (),
      isCancelled = () => false,
      failCancelled = () => throw new IllegalStateException("one-shot HTTP/2 upload is not cancellable"),
    )

    val bodyComplete =
      try
        H2Upload.send(
          StreamId,
          upload,
          demux,
          () => negotiated.maxFrameSize,
          () => negotiated.connSendWindow,
          () => negotiated.streamSendWindow,
          length => negotiated.connSendWindow -= length,
          length => negotiated.streamSendWindow -= length,
          writeData = (chunk, endStream) =>
            writeLock.synchronized {
              writeFrame(output, Data(StreamId, chunk, endStream))
              output.flush()
            },
          onCommitted = () => (),
          isCancelled = () => false,
          failCancelled = () => throw new IllegalStateException("one-shot HTTP/2 upload is not cancellable"),
        )
      finally upload.close()

    if (!bodyComplete) {
      // The response completed before the request body did: close the local
      // stream half so a peer that has not sent its own reset yet sees the
      // upload cancelled, then deliver the buffered response.
      try
        writeLock.synchronized {
          writeFrame(output, RstStream(StreamId, H2Error.Code.NO_ERROR))
          output.flush()
        }
      catch { case _: Throwable => () }
    }

    readResponse(reader, output, maxBodyBytes, pending)
  }

  private final class Negotiated(
    var maxFrameSize: Int,
    var connSendWindow: Int,
    var streamInitialWindow: Int,
    var streamSendWindow: Int,
  )

  private def applySettings(settings: List[Setting], negotiated: Negotiated): Unit =
    settings.foreach {
      case Setting(id, value) if id == Setting.MAX_FRAME_SIZE      =>
        negotiated.maxFrameSize = math.min(math.max(value.toInt, 16384), 16777215)
      case Setting(id, value) if id == Setting.INITIAL_WINDOW_SIZE =>
        val next  = math.min(math.max(value.toLong, 0L), Int.MaxValue.toLong).toInt
        val delta = next.toLong - negotiated.streamInitialWindow.toLong
        negotiated.streamInitialWindow = next
        negotiated.streamSendWindow =
          math.min(math.max(negotiated.streamSendWindow.toLong + delta, 0L), Int.MaxValue.toLong).toInt
      case _                                                       => ()
    }

  private def awaitServerSettings(reader: FrameReader, output: OutputStream): Negotiated = {
    val negotiated = new Negotiated(DefaultMaxFrame, DefaultSendWindow, DefaultSendWindow, DefaultSendWindow)
    var done       = false
    while (!done) {
      reader.readFrame() match {
        case Settings(false, settings)                 =>
          applySettings(settings, negotiated)
          writeFrame(output, Settings(ack = true, Nil))
          output.flush()
          done = true
        case Settings(true, _)                         => ()
        case Ping(false, data)                         =>
          writeFrame(output, Ping(ack = true, data))
          output.flush()
        case WindowUpdate(ConnectionStream, increment) =>
          negotiated.connSendWindow += increment
        case WindowUpdate(StreamId, increment)         =>
          negotiated.streamSendWindow += increment
        case _                                         => ()
      }
    }
    negotiated
  }

  private[http] def pseudoHeaders(
    request: Request,
    scheme: String,
    authority: String,
    target: String,
  ): List[HeaderField] =
    List(
      HeaderField(":method", request.method.name),
      HeaderField(":path", target),
      HeaderField(":scheme", scheme),
      HeaderField(":authority", authority),
    )

  private[http] def requestHeaders(request: Request, contentLength: Option[Long]): List[HeaderField] = {
    val builder = List.newBuilder[HeaderField]
    request.headers.toList.foreach { case (name, value) =>
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      if (!lower.startsWith(":") && lower != "host" && lower != "content-length" && !ConnectionHeaders.contains(lower))
        builder += HeaderField(lower, value)
    }
    contentLength.foreach(length => builder += HeaderField("content-length", length.toString))
    builder.result()
  }

  private def nextResponseFrame(reader: FrameReader, pending: UploadResponseBuffer): H2Frame = {
    val buffered = pending.poll()
    if (buffered != null) buffered else reader.readFrame()
  }

  private def readResponse(
    reader: FrameReader,
    output: OutputStream,
    maxBodyBytes: Long,
    pending: UploadResponseBuffer,
  ): Response = {
    val headerBytes = new ByteArrayOutputStream()
    var endStream   = false
    var headersDone = false
    while (!headersDone) {
      nextResponseFrame(reader, pending) match {
        case Headers(StreamId, block, streamEnd, endHeaders, _, _) =>
          appendBounded(headerBytes, block)
          endStream = streamEnd
          if (endHeaders) headersDone = true
          else readContinuations(reader, output, headerBytes, pending)
        case Ping(false, data)                                     =>
          writeFrame(output, Ping(ack = true, data))
          output.flush()
        case Settings(false, _)                                    =>
          writeFrame(output, Settings(ack = true, Nil))
          output.flush()
        case RstStream(StreamId, code)                             =>
          throw new IOException("HTTP/2 stream reset while awaiting response headers: " + code)
        case GoAway(_, code, _)                                    =>
          throw new IOException("HTTP/2 connection closed (GOAWAY) while awaiting response headers: " + code)
        case PushPromise(_, _, _, _, _)                            =>
          throw protocolError("server push is disabled (SETTINGS_ENABLE_PUSH=0)")
        case Data(other, _, _, _) if other != StreamId             =>
          throw protocolError(s"DATA for inactive stream $other (active stream is $StreamId)")
        case Headers(other, _, _, _, _, _) if other != StreamId    =>
          throw protocolError(s"HEADERS for inactive stream $other (active stream is $StreamId)")
        case Continuation(other, _, _) if other != StreamId        =>
          throw protocolError(s"CONTINUATION for inactive stream $other (active stream is $StreamId)")
        case _                                                     => ()
      }
    }

    val fields = Hpack.decode(Chunk.fromArray(headerBytes.toByteArray)) match {
      case Right(decoded) => decoded
      case Left(error)    => throw new IOException("Failed to HPACK-decode response headers: " + error)
    }
    val status = fields.collectFirst { case HeaderField(":status", value, _) => value } match {
      case Some(value) =>
        try Status.fromInt(value.toInt)
        catch {
          case _: NumberFormatException => throw new IOException("Invalid HTTP/2 :status pseudo-header: " + value)
        }
      case None        => throw new IOException("HTTP/2 response headers carry no :status pseudo-header")
    }

    val builder = HeadersBuilder.make()
    fields.foreach {
      case HeaderField(name, value, _) if !name.startsWith(":") => builder.add(name, value)
      case _                                                    => ()
    }
    val headers = builder.build()

    val bodyBytes   =
      if (endStream) Array.emptyByteArray
      else readBody(reader, output, maxBodyBytes, pending)
    val contentType =
      headers.get(Header.ContentType).map(_.value).getOrElse(ContentType.`application/octet-stream`)

    Response(
      status = status,
      headers = headers,
      body = Body.fromArray(bodyBytes, contentType),
      version = Version.`HTTP/2.0`,
    )
  }

  private def readContinuations(
    reader: FrameReader,
    output: OutputStream,
    headerBytes: ByteArrayOutputStream,
    pending: UploadResponseBuffer,
  ): Unit = {
    var done = false
    while (!done) {
      nextResponseFrame(reader, pending) match {
        case Continuation(StreamId, block, endHeaders)          =>
          appendBounded(headerBytes, block)
          if (endHeaders) done = true
        case Ping(false, data)                                  =>
          writeFrame(output, Ping(ack = true, data))
          output.flush()
        case Settings(false, _)                                 =>
          writeFrame(output, Settings(ack = true, Nil))
          output.flush()
        case RstStream(StreamId, code)                          =>
          throw new IOException("HTTP/2 stream reset inside CONTINUATION sequence: " + code)
        case GoAway(_, code, _)                                 =>
          throw new IOException("HTTP/2 connection closed (GOAWAY) inside CONTINUATION sequence: " + code)
        case PushPromise(_, _, _, _, _)                         =>
          throw protocolError("server push is disabled (SETTINGS_ENABLE_PUSH=0)")
        case Data(other, _, _, _) if other != StreamId          =>
          throw protocolError(s"DATA for inactive stream $other (active stream is $StreamId)")
        case Headers(other, _, _, _, _, _) if other != StreamId =>
          throw protocolError(s"HEADERS for inactive stream $other (active stream is $StreamId)")
        case Continuation(other, _, _) if other != StreamId     =>
          throw protocolError(s"CONTINUATION for inactive stream $other (active stream is $StreamId)")
        case other                                              =>
          throw new IOException("Expected HTTP/2 CONTINUATION but received: " + other)
      }
    }
  }

  private def readBody(
    reader: FrameReader,
    output: OutputStream,
    maxBodyBytes: Long,
    pending: UploadResponseBuffer,
  ): Array[Byte] = {
    val collected = new ByteArrayOutputStream()
    var total     = 0L
    var done      = false
    while (!done) {
      nextResponseFrame(reader, pending) match {
        case Data(StreamId, data, streamEnd, padLength)         =>
          val len       = data.length
          if (total + len > maxBodyBytes) throw ResponseBodyTooLarge(maxBodyBytes)
          val bytes     = data.toArray
          collected.write(bytes, 0, bytes.length)
          total += bytes.length
          // Replenish connection- and stream-level flow-control windows as we
          // consume, including DATA padding wire bytes (pad length byte +
          // padding), so padded DATA frames never drain the window to zero.
          val flowBytes = bytes.length.toLong + (if (padLength >= 0) 1L + padLength.toLong else 0L)
          if (flowBytes > 0L) {
            val increment = math.min(flowBytes, Int.MaxValue.toLong).toInt
            if (streamEnd) {
              // The body is complete: return connection-level credit only. No
              // stream-level credit is needed after END_STREAM, and a peer
              // that resets the idle one-shot connection immediately after
              // END_STREAM must not turn a fully received body into a failure.
              try {
                writeFrame(output, WindowUpdate(ConnectionStream, increment))
                output.flush()
              } catch {
                case _: IOException => ()
              }
            } else {
              writeFrame(output, WindowUpdate(ConnectionStream, increment))
              writeFrame(output, WindowUpdate(StreamId, increment))
              output.flush()
            }
          }
          if (streamEnd) done = true
        case Headers(StreamId, _, streamEnd, _, _, _)           =>
          if (streamEnd) done = true
        case Ping(false, data)                                  =>
          writeFrame(output, Ping(ack = true, data))
          output.flush()
        case Settings(false, _)                                 =>
          writeFrame(output, Settings(ack = true, Nil))
          output.flush()
        case RstStream(StreamId, code)                          =>
          throw new IOException("HTTP/2 stream reset while reading response body: " + code)
        case GoAway(_, code, _)                                 =>
          throw new IOException("HTTP/2 connection closed (GOAWAY) while reading response body: " + code)
        case PushPromise(_, _, _, _, _)                         =>
          throw protocolError("server push is disabled (SETTINGS_ENABLE_PUSH=0)")
        case Data(other, _, _, _) if other != StreamId          =>
          throw protocolError(s"DATA for inactive stream $other (active stream is $StreamId)")
        case Headers(other, _, _, _, _, _) if other != StreamId =>
          throw protocolError(s"HEADERS for inactive stream $other (active stream is $StreamId)")
        case Continuation(other, _, _) if other != StreamId     =>
          throw protocolError(s"CONTINUATION for inactive stream $other (active stream is $StreamId)")
        case _                                                  => ()
      }
    }
    collected.toByteArray
  }

  private def appendBounded(into: ByteArrayOutputStream, block: Chunk[Byte]): Unit = {
    if (into.size() + block.length > MaxHeaderBytes)
      throw new IOException("HTTP/2 response header block exceeds 64 KiB cap")
    into.write(block.toArray, 0, block.length)
  }

  private def writeFrame(output: OutputStream, frame: H2Frame): Unit = {
    val bytes = FrameCodec.encode(frame).toArray
    output.write(bytes, 0, bytes.length)
  }

  private def protocolError(message: String): IOException =
    new IOException("HTTP/2 protocol error: " + message)

  private final class FrameReader(input: InputStream) {
    private var buffer = Chunk.empty[Byte]

    def readFrame(): H2Frame = {
      var result: H2Frame = null
      while (result == null) {
        FrameCodec.decode(buffer) match {
          case Right((decoded, rest))         =>
            buffer = rest
            result = decoded
          case Left(H2Error.InsufficientData) =>
            val chunk = new Array[Byte](8192)
            val read  = input.read(chunk)
            if (read < 0) throw new EOFException("HTTP/2 connection closed mid-frame")
            buffer = buffer ++ Chunk.fromArray(java.util.Arrays.copyOf(chunk, read))
          case Left(error)                    =>
            throw new IOException("Failed to decode HTTP/2 frame: " + error)
        }
      }
      result
    }
  }
}
