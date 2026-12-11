package zio.http.body

import zio.blocks.chunk.Chunk
import zio.test._

import zio.http.{Body, Headers, Method, Path, Request, Response, Status, URL, Version}

/**
 * Unit contract of the one-shot body cursor: chunk order, byte accounting, text
 * limits and the runtime half of linearity (an exhausted cursor cannot be
 * pulled, and a drained body cannot be discarded).
 */
object BodyCursorSpec extends ZIOSpecDefault {

  private def source(chunk: Chunk[Byte]): BodySource = BodySource.fromChunk(chunk)

  private def bytes(n: Int): Chunk[Byte] =
    Chunk.fromArray(Array.tabulate(n)(i => (i % 251).toByte))

  private def request(source: BodySource): TypedRequest[HasBody] =
    TypedRequest.hasBody(
      Request(Method.POST, URL.fromPath(Path.root), Headers.empty, Body.empty, Version.`HTTP/1.1`),
      source,
    )

  def spec = suite("BodyCursorSpec")(
    test("next returns the body as one chunk and then End") {
      val chunk = Chunk.fromArray(Array[Byte](1, 2, 3))
      val c     = new BodyCursor(source(chunk))

      assertTrue(
        c.next() == Read.Data(chunk),
        c.bytesRead == 3L,
        c.next() == Read.End,
        c.isEnded,
      )
    },
    test("an exhausted cursor cannot be pulled again") {
      val c = new BodyCursor(source(bytes(4)))
      c.drain()

      assertTrue(scala.util.Try(c.next()).failed.toOption.exists(_.isInstanceOf[IllegalStateException]))
    },
    test("readAll returns the terminal token and every byte") {
      val chunk          = Chunk.fromArray(Array[Byte](1, 2, 3, 4))
      val (drained, all) = new BodyCursor(source(chunk)).readAll()

      assertTrue(all == chunk, drained.bytesRead == 4L)
    },
    test("text decodes UTF-8 and reports the terminal token") {
      val chunk            = Chunk.fromArray("héllo".getBytes("UTF-8"))
      val (drained, value) = new BodyCursor(source(chunk)).text(64)

      assertTrue(value == "héllo", drained.bytesRead == chunk.length.toLong)
    },
    test("text over the limit throws BodyLimitExceeded") {
      val result = scala.util.Try(new BodyCursor(source(bytes(32))).text(8))

      assertTrue(result.failed.toOption.exists(_.isInstanceOf[BodyLimitExceeded]))
    },
    test("discard after a full read is rejected") {
      val typed   = request(source(bytes(3)))
      val drained = typed.cursor.readAll()._1
      val result  = scala.util.Try(typed.discard(Response.text(Status.BadRequest, "no")))

      assertTrue(
        drained.bytesRead == 3L,
        result.failed.toOption.exists(_.isInstanceOf[IllegalStateException]),
      )
    },
    test("discard before reading leaves the body unread and blocks a later cursor") {
      val typed  = request(source(bytes(3)))
      val result = typed.discard(Response.text(Status.PayloadTooLarge, "no"))

      assertTrue(
        result.response == Response.text(Status.PayloadTooLarge, "no"),
        scala.util.Try(typed.cursor).failed.toOption.exists(_.isInstanceOf[IllegalStateException]),
      )
    },
  )
}
