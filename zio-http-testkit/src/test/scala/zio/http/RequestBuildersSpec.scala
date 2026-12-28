package zio.http

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.blocks.schema.Schema
import zio.http.ResultType._
import zio.http.schema._
import zio.test._

object RequestBuildersSpec extends ZIOHttpSpec {

  final case class Payload(name: String, count: Int)

  private implicit val payloadSchema: Schema[Payload] = Schema.derived[Payload]

  private val payload = Payload("Ada", 2)
  private val url     = URL.root / "items"

  def spec = suite("RequestBuilders")(
    test("postJson encodes the value with BodyCodec and sets the JSON content type") {
      val request = Request.postJson[Payload](url, payload)
      assertTrue(
        request.method == Method.POST,
        request.url == url,
        request.headers.rawGet("content-type").toOption == Some("application/json"),
        request.bodyAs[Payload] == payload,
      )
    },
    test("putJson and patchJson build method-specific JSON requests") {
      val put    = Request.putJson[Payload](url, payload)
      val patch  = Request.patchJson[Payload](url, payload)
      val delete = Request.deleteJson[Payload](url, payload)
      val get    = Request.getJson[Payload](url, payload)
      assertTrue(
        put.method == Method.PUT && put.bodyAs[Payload] == payload,
        patch.method == Method.PATCH && patch.bodyAs[Payload] == payload,
        delete.method == Method.DELETE && delete.bodyAs[Payload] == payload,
        get.method == Method.GET && get.bodyAs[Payload] == payload,
        get.headers.rawGet("content-type").toOption == Some("application/json"),
      )
    },
    test("multipart encodes a MultipartForm with a generated boundary and decodes back") {
      val form    = MultipartForm(
        Chunk(
          MultipartPart.Text("title", "hello"),
          MultipartPart.Simple("tag", "a"),
        ),
      )
      val request = Request.multipart(url, form)
      val decoded = request.asMultipartForm
      assertTrue(
        request.method == Method.POST,
        request.headers.rawGet("content-type").toOption.exists(_.contains("multipart/form-data")),
        decoded.toOption.exists(_.getText("title") == Maybe.present("hello")),
        decoded.toOption.exists(_.getText("tag") == Maybe.present("a")),
      )
    },
    test("multipart accepts an explicit boundary and custom method") {
      val form     = MultipartForm(Chunk(MultipartPart.Text("field", "value")))
      val boundary = Boundary("test-boundary-123")
      val request  = Request.multipart(Method.PUT, url, form, boundary)
      val decoded  = request.asMultipartForm
      assertTrue(
        request.method == Method.PUT,
        request.headers.rawGet("content-type").toOption == Some(s"multipart/form-data; boundary=$boundary"),
        decoded.toOption.exists(_.getText("field") == Maybe.present("value")),
      )
    },
    test("multipart builds from individual parts and postMultipart is an alias") {
      val request = Request.multipart(url, MultipartPart.Text("a", "b"))
      val alias   = Request.postMultipart(url, MultipartForm(Chunk(MultipartPart.Text("c", "d"))))
      assertTrue(
        request.asMultipartForm.toOption.exists(_.getText("a") == Maybe.present("b")),
        alias.method == Method.POST,
        alias.asMultipartForm.toOption.exists(_.getText("c") == Maybe.present("d")),
      )
    },
  )
}
