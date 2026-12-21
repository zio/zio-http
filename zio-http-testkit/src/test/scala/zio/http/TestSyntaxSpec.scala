package zio.http

import zio.blocks.schema.Schema
import zio.http.schema.BodyCodec
import zio.test._

import zio.http.ResultType._

object TestSyntaxSpec extends ZIOHttpSpec {

  final case class Payload(name: String, count: Int)

  private implicit val payloadSchema: Schema[Payload] = Schema.derived[Payload]

  private val payload  = Payload("Ada", 2)
  private val jsonBody = BodyCodec.json[Payload].encode(payload)

  def spec = suite("TestSyntax")(
    test("assertOk and assertStatus factories work with zio-test assert") {
      val response = Response.ok(jsonBody)
      assert(response)(TestAssertions.assertOk) &&
      assert(Response(Status.Created))(TestAssertions.assertStatus(Status.Created))
    },
    test("assertBody and assertBodyText decode response bodies") {
      val jsonResponse = Response.ok(jsonBody)
      val textResponse = Response.text("hello")
      assert(jsonResponse)(TestAssertions.assertBody(payload)) &&
      assert(textResponse)(TestAssertions.assertBodyText("hello"))
    },
    test("assertHeader checks the response header value") {
      val response = Response.text("hello").addHeader("x-test", "yes")
      assert(response)(TestAssertions.assertHeader("x-test", "yes")) &&
      assert(response)(TestAssertions.assertHeader("X-Test", "yes"))
    },
    test("bodyAs decodes the response body with BodyCodec") {
      val response = Response.ok(jsonBody)
      assertTrue(
        response.bodyAs[Payload] == payload,
        TestAssertions.bodyAs[Payload](response) == payload,
      )
    },
    test("Response extension assertions return passing TestResults") {
      val response = Response.ok(jsonBody).addHeader("x-test", "yes")
      response.assertOk &&
      response.assertStatus(Status.Ok) &&
      response.assertBody(payload) &&
      response.assertBodyText("""{"name":"Ada","count":2}""") &&
      response.assertHeader("x-test", "yes")
    },
  )
}
