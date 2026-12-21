package zio.http

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

object LiveTestServerSpec extends ZIOHttpSpec {

  private val routes: Routes[Any] = Routes(
    Route(RoutePattern.GET, Handler.fromRequest((_: Request) => Response.text("live-ok"))),
    Route(
      RoutePattern(Method.POST, "/echo"),
      Handler.fromRequest((request: Request) => Response.text(request.body.asString())),
    ),
  )

  override def spec = suite("LiveTestServer")(
    test("H2C server answers real loopback requests through its pooled client") {
      ZIO.attemptBlocking {
        LiveTestServer.withServer(routes, Context.empty) { server =>
          val response = server.client.send(Request.get(server.url("/")))
          val echo     = server.client.send(Request.post(server.url("/echo"), Body.fromString("h2c-echo")))
          assertTrue(
            server.port > 0,
            response.status == Status.Ok,
            response.version == Version.`HTTP/2.0`,
            response.body.asString() == "live-ok",
            echo.status == Status.Ok,
            echo.body.asString() == "h2c-echo",
          )
        }
      }
    },
    test("H1C server answers real loopback requests through the JDK h1.1 client leg") {
      ZIO.attemptBlocking {
        LiveTestServer.withServer(Protocol.H1C(), routes, Context.empty) { server =>
          val response = server.client.send(Request.get(server.url("/")))
          val echo     = server.client.send(Request.post(server.url("/echo"), Body.fromString("h1c-echo")))
          assertTrue(
            server.port > 0,
            response.status == Status.Ok,
            response.version == Version.`HTTP/1.1`,
            response.body.asString() == "live-ok",
            echo.status == Status.Ok,
            echo.body.asString() == "h1c-echo",
          )
        }
      }
    },
    test("acquireRelease fixture shuts down the server and releases its port") {
      ZIO.scoped {
        ZIO
          .acquireRelease(
            ZIO.attemptBlocking(LiveTestServer.serve(routes, Context.empty)),
          )(server => ZIO.succeed(server.shutdownAndWait()))
          .flatMap { server =>
            ZIO.attemptBlocking {
              val port     = server.port
              val response = server.client.send(Request.get(server.url("/")))
              server.shutdownAndWait()
              val stopped  = !server.isRunning
              val rebind   = new java.net.ServerSocket()
              val released =
                try {
                  rebind.setReuseAddress(true)
                  rebind.bind(new java.net.InetSocketAddress("127.0.0.1", port))
                  true
                } catch {
                  case _: Throwable => false
                } finally rebind.close()
              assertTrue(
                response.status == Status.Ok,
                response.body.asString() == "live-ok",
                stopped,
                released,
              )
            }
          }
      }
    },
  ) @@ sequential
}
