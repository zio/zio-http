package zio.http.zio

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test._

import _root_.zio.http._
import _root_.zio.http.zio._

object TestKitZioSpec extends ZIOSpecDefault {

  private def route(method: Method, path: Path, body: String): Route[Any] =
    Route(RoutePattern(method, path), Handler.fromRequest((_: Request) => Response.text(body)))

  def spec = suite("TestKitZio")(
    test("TestServer.layer provides a service with addRoute/client/send accessors") {
      val program =
        for {
          _        <- TestServer.addRoute(route(Method.GET, Path("/hello"), "server-ok"))
          client   <- TestServer.client
          response <- TestServer.send(Request.get(URL.root / "hello"))
        } yield assertTrue(
          response.status == Status.Ok,
          response.body.asString() == "server-ok",
          client.send(Request.get(URL.root / "hello")).body.asString() == "server-ok",
        )
      program.provideLayer(TestServer.layer)
    },
    test("TestClient.layer provides route and fallback handler accessors") {
      val program = for {
        _        <- TestClient.withFallbackHandler(_ => Response.text("fallback"))
        _        <- TestClient.addRoute(route(Method.GET, Path("/routed"), "routed"))
        routed   <- TestClient.send(Request.get(URL.root / "routed"))
        fallback <- TestClient.send(Request.get(URL.root / "missing"))
        client   <- ZIO.service[TestClient]
      } yield assertTrue(
        routed.status == Status.Ok,
        routed.body.asString() == "routed",
        fallback.body.asString() == "fallback",
        client.send(Request.get(URL.root / "missing")).body.asString() == "fallback",
      )
      program.provideLayer(TestClient.layer)
    },
    test("TestClient.addRequestResponse registers exact request/response pairs") {
      val expected = Request.get(URL.root / "exact")
      val program  =
        for {
          _        <- TestClient.addRequestResponse(expected, Response.text("exact-ok"))
          response <- TestClient.send(expected)
          other    <- TestClient.send(Request.get(URL.root / "other"))
        } yield assertTrue(
          response.body.asString() == "exact-ok",
          other.status == Status.NotFound,
        )
      program.provideLayer(TestClient.layer)
    },
    test("LiveTestServer.layer starts and releases a real loopback server") {
      val liveRoutes = Routes(route(Method.GET, Path("/live"), "live-zio"))
      val program    =
        for {
          server   <- ZIO.service[LiveTestServer]
          response <- ZIO.attemptBlocking(server.client.send(Request.get(server.url("/live"))))
        } yield assertTrue(
          response.status == Status.Ok,
          response.body.asString() == "live-zio",
        )
      program.provideLayer(LiveTestServer.layer(liveRoutes, Context.empty))
    },
  )
}
