package zio.http

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.{DeflaterOutputStream, GZIPInputStream, GZIPOutputStream, InflaterInputStream}

import scala.collection.mutable

import zio.blocks.chunk.Chunk
import zio.blocks.streams.Stream
import zio.http.h1.H1RawClientFixture.RawH1Client
import zio.http.h2.H2Error
import zio.http.h2.H2Frame._
import zio.http.h2.H2RawClientFixture.RawWireH2Client
import zio.http.h2.hpack.HeaderField

/**
 * Small wire-level helpers shared by the server compression/decompression
 * integration specs: real zlib encode/decode, per-protocol raw clients that can
 * send arbitrary headers and multi-chunk request bodies, and a uniform response
 * view across H1 and H2.
 */
object CompressionTestSupport {

  final case class WireResponse(
    status: Int,
    headers: Map[String, List[String]],
    body: Chunk[Byte],
  ) {
    def header(name: String): Option[String] =
      headers.get(name.toLowerCase(Locale.ROOT)).flatMap(_.headOption)

    def headerValues(name: String): List[String] =
      headers.getOrElse(name.toLowerCase(Locale.ROOT), Nil)

    def bodyText: String = new String(body.toArray, StandardCharsets.UTF_8)
  }

  sealed trait ClientOutcome
  object ClientOutcome {
    final case class Responded(response: WireResponse) extends ClientOutcome
    final case class Reset(code: H2Error.Code)         extends ClientOutcome
    case object Closed                                 extends ClientOutcome
  }

  trait WireClient extends AutoCloseable {
    def request(
      method: String,
      path: String,
      headers: List[(String, String)] = Nil,
      body: Seq[Chunk[Byte]] = Nil,
      declaredLength: Option[Long] = None,
    ): ClientOutcome

    /**
     * Reads one byte from a persistent H1 connection (-1 means clean close).
     */
    def readByte(): Int = -1
  }

  def gzip(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val gz  = new GZIPOutputStream(out)
    gz.write(bytes)
    gz.finish()
    gz.close()
    out.toByteArray
  }

  def deflate(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val dos = new DeflaterOutputStream(out)
    dos.write(bytes)
    dos.finish()
    dos.close()
    out.toByteArray
  }

  def gunzip(bytes: Chunk[Byte]): Array[Byte] = {
    val in = new GZIPInputStream(new ByteArrayInputStream(bytes.toArray))
    try in.readAllBytes()
    finally in.close()
  }

  def inflate(bytes: Chunk[Byte]): Array[Byte] = {
    val in = new InflaterInputStream(new ByteArrayInputStream(bytes.toArray))
    try in.readAllBytes()
    finally in.close()
  }

  def streamOf(bytes: Array[Byte]): Stream[Nothing, Byte] =
    Stream.fromInputStream(new ByteArrayInputStream(bytes)).catchAll(t => Stream.die(t))

  final class RawH1CompressionClient(port: Int) extends WireClient {
    private val client = new RawH1Client(port)

    override def request(
      method: String,
      path: String,
      headers: List[(String, String)] = Nil,
      body: Seq[Chunk[Byte]] = Nil,
      declaredLength: Option[Long] = None,
    ): ClientOutcome = {
      val hasBody    = body.nonEmpty
      val chunked    = hasBody && declaredLength.isEmpty
      val framing    =
        if (chunked) List("Transfer-Encoding" -> "chunked")
        else
          declaredLength match {
            case Some(length) => List("Content-Length" -> length.toString)
            case None         => Nil
          }
      val allHeaders = ("Host" -> "127.0.0.1") :: headers ++ framing
      val head       =
        s"$method $path HTTP/1.1\r\n" + allHeaders.map { case (name, value) => s"$name: $value" }.mkString("\r\n") +
          "\r\n\r\n"
      client.sendRaw(head)
      if (chunked) {
        body.foreach { chunk =>
          client.sendRaw(Integer.toHexString(chunk.length) + "\r\n")
          client.sendRaw(chunk.toArray)
          client.sendRaw("\r\n")
        }
        client.sendRaw("0\r\n\r\n")
      } else body.foreach(chunk => client.sendRaw(chunk.toArray))
      val response   = client.readResponse(readBody = method != "HEAD")
      ClientOutcome.Responded(WireResponse(response.status, response.headers, response.body))
    }

    override def readByte(): Int = client.readByte()

    override def close(): Unit = client.close()
  }

  final class RawH2CompressionClient(port: Int, timeoutMs: Int = 15000)
      extends RawWireH2Client(port, timeoutMs)
      with WireClient {

    private sealed trait BufferedEvent
    private final case class BufferedHeaders(fields: List[HeaderField], endStream: Boolean) extends BufferedEvent
    private final case class BufferedData(data: Chunk[Byte], endStream: Boolean)            extends BufferedEvent
    private final case class BufferedReset(code: H2Error.Code)                              extends BufferedEvent

    private val frameBuffer: mutable.Map[Int, mutable.Queue[BufferedEvent]] =
      mutable.Map.empty
    private var goAwaySeen                                                  = false

    handshake()

    def sawGoAway: Boolean = goAwaySeen

    override def request(
      method: String,
      path: String,
      headers: List[(String, String)] = Nil,
      body: Seq[Chunk[Byte]] = Nil,
      declaredLength: Option[Long] = None,
    ): ClientOutcome = {
      val fields   =
        List(
          HeaderField(":method", method),
          HeaderField(":path", path),
          HeaderField(":scheme", "http"),
          HeaderField(":authority", s"127.0.0.1:$port"),
        ) ++ headers.map { case (name, value) => HeaderField(name.toLowerCase(Locale.ROOT), value) } ++
          declaredLength.map(length => HeaderField("content-length", length.toString))
      val hasBody  = body.nonEmpty
      val streamId = nextStreamId()
      sendFrame(
        Headers(
          streamId = streamId,
          headerBlock = encoder.encode(fields),
          endStream = !hasBody,
          endHeaders = true,
        ),
      )
      if (hasBody) {
        var index = 0
        while (index < body.length) {
          sendFrame(Data(streamId, body(index), endStream = index == body.length - 1))
          index += 1
        }
      }
      await(streamId)
    }

    private var streamCounter = -1

    private def nextStreamId(): Int = {
      streamCounter += 2
      streamCounter
    }

    def await(streamId: Int): ClientOutcome = {
      val headers = mutable.ListBuffer.empty[HeaderField]
      var body    = Chunk.empty[Byte]
      var done    = false
      var result  = Option.empty[ClientOutcome]
      while (!done && result.isEmpty) {
        nextEventFor(streamId) match {
          case Some(BufferedHeaders(fields, end)) =>
            headers ++= fields
            done = end
          case Some(BufferedData(data, end))      =>
            body = body ++ data
            done = end
          case Some(BufferedReset(code))          =>
            result = Some(ClientOutcome.Reset(code))
          case None                               =>
            result = Some(ClientOutcome.Closed)
        }
      }
      result.getOrElse {
        val status          = headers
          .find(_.name == ":status")
          .map(_.value.toInt)
          .getOrElse(throw new AssertionError("Missing :status"))
        val responseHeaders =
          headers
            .filterNot(_.name.startsWith(":"))
            .groupMap(_.name.toLowerCase(Locale.ROOT))(_.value)
            .view
            .mapValues(
              _.toList,
            )
            .toMap
        ClientOutcome.Responded(WireResponse(status, responseHeaders, body))
      }
    }

    private def nextEventFor(streamId: Int): Option[BufferedEvent] = {
      frameBuffer.get(streamId) match {
        case Some(queue) if queue.nonEmpty => return Some(queue.dequeue())
        case _                             => ()
      }
      while (true) {
        val frame = readFrame()
        frame match {
          case Settings(false, _)                => sendFrame(Settings(ack = true, Nil))
          case Settings(true, _)                 => ()
          case WindowUpdate(_, _)                => ()
          case Headers(sid, block, end, _, _, _) =>
            val fields = decoder.decode(block) match {
              case Right(decoded) => decoded
              case Left(error)    => throw new AssertionError("HPACK decode: " + error)
            }
            val event  = BufferedHeaders(fields, end)
            if (sid == streamId) return Some(event)
            else frameBuffer.getOrElseUpdate(sid, mutable.Queue.empty).enqueue(event)
          case Data(sid, data, end, _)           =>
            if (data.nonEmpty) {
              sendFrame(WindowUpdate(0, data.length))
              sendFrame(WindowUpdate(sid, data.length))
            }
            val event = BufferedData(data, end)
            if (sid == streamId) return Some(event)
            else frameBuffer.getOrElseUpdate(sid, mutable.Queue.empty).enqueue(event)
          case RstStream(sid, code)              =>
            val event = BufferedReset(code)
            if (sid == streamId) return Some(event)
            else frameBuffer.getOrElseUpdate(sid, mutable.Queue.empty).enqueue(event)
          case GoAway(_, _, _)                   =>
            goAwaySeen = true
            return None
          case _                                 => ()
        }
      }
      None
    }
  }
}
