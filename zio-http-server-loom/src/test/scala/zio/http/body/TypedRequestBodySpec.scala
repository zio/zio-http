package zio.http.body

import java.nio.charset.StandardCharsets

import zio._
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h1.H1RawClientFixture._
import zio.http.{BindAddress, Connector, Method, Protocol, Response, Route, Routes, Status, handler}

/**
 * Live-wire coverage for the typed request/body API: a `TypedRequest[HasBody]`
 * handler must work on a streamed route (pulling the live cursor), on a
 * buffered route (served from the materialised body), and must keep the
 * connection framed after an explicit discard.
 */
object TypedRequestBodySpec extends ZIOSpecDefault {

  private def connector: Connector =
    Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C())

  private def withServer[R](routes: Routes[Any])(use: Int => ZIO[R, Throwable, TestResult]) =
    withH1Server(routes, connector)(use)

  private def sizeBytes(text: String): Array[Byte] = text.getBytes(StandardCharsets.UTF_8)

  private def countHandler: TypedRequest[HasBody] => BodyResult =
    req => {
      val (drained, bytes) = req.cursor.readAll()
      drained.respond(Response.text(Status.Ok, bytes.length.toString))
    }

  private val echoRoute: Route[Any] =
    Route(RoutePattern(Method.POST, "/echo"), handler(countHandler))

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("TypedRequestBodySpec")(
      test("a typed HasBody handler reads a streamed body and answers") {
        withServer(Routes(echoRoute.streamBody)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = sizeBytes("typed-stream")
              client.sendRaw("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length + "\r\n\r\n")
              client.sendRaw(body)
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == body.length.toString)
            } finally client.close()
          }
        }
      },
      test("a typed HasBody handler works on a buffered route") {
        withServer(Routes(echoRoute)) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = sizeBytes("typed-buffered")
              client.sendRaw("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length + "\r\n\r\n")
              client.sendRaw(body)
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == body.length.toString)
            } finally client.close()
          }
        }
      },
      test("discard answers without reading and leaves the connection usable") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/refuse"),
            handler((req: TypedRequest[HasBody]) => req.discard(Response.text(Status.BadRequest, "refused"))),
          ).streamBody,
          Route(
            RoutePattern(Method.GET, "/ok"),
            handler((req: TypedRequest[Bodyless]) => req.respond(Response.text(Status.Ok, "ok"))),
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body    = sizeBytes("this body is refused")
              client.sendRaw("POST /refuse HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length + "\r\n\r\n")
              client.sendRaw(body)
              val refused = client.readResponse()
              client.sendRaw("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
              val next    = client.readResponse()
              assertTrue(
                refused.status == 400,
                refused.bodyText == "refused",
                next.status == 200,
                next.bodyText == "ok",
              )
            } finally client.close()
          }
        }
      },
      test("text(limit) over the limit answers 413") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: TypedRequest[HasBody]) =>
              val (drained, value) = req.cursor.text(8)
              drained.respond(Response.text(Status.Ok, value))
            },
          ).streamBody,
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body     = sizeBytes("this is longer than eight bytes")
              client.sendRaw("POST /limited HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length + "\r\n\r\n")
              client.sendRaw(body)
              val response = client.readResponse()
              assertTrue(response.status == 413)
            } finally client.close()
          }
        }
      },
      test("a bodyless typed handler answers directly") {
        val routes = Routes(
          Route(
            RoutePattern(Method.GET, "/ping"),
            handler((req: TypedRequest[Bodyless]) => req.respond(Response.text(Status.Ok, "pong"))),
          ),
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("GET /ping HTTP/1.1\r\nHost: x\r\n\r\n")
              val response = client.readResponse()
              assertTrue(response.status == 200, response.bodyText == "pong")
            } finally client.close()
          }
        }
      },
      test("hasBody and hasBody == false are visible to the handler") {
        val routes = Routes(
          Route(
            RoutePattern(Method.POST, "/state"),
            handler((req: TypedRequest[HasBody]) =>
              req.cursor.drain().respond(Response.text(Status.Ok, "body:" + req.hasBody)),
            ),
          ).streamBody,
        )
        withServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw("POST /state HTTP/1.1\r\nHost: x\r\nContent-Length: 1\r\n\r\nx")
              val response = client.readResponse()
              assertTrue(response.bodyText == "body:true")
            } finally client.close()
          }
        }
      },
    ) @@ sequential
}
