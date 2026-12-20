package example.middleware

import zio._
import zio.blocks.endpoint.RoutePattern
import zio.test._

import zio.http._
import zio.http.h1.H1RawClientFixture._

/**
 * Custom middleware authored outside package `zio.http`: compiled against the
 * public `Handler.extracted`, `Routes#mapHandlers`, `Route#withHandler`, and
 * `Route#bodyLimit` APIs, and pinned on the wire so wrapping preserves route
 * metadata such as the per-route body limit.
 */
object ExternalMiddlewareSpec extends ZIOSpecDefault {

  private val customMiddleware: Middleware[Any, Any] =
    new Middleware[Any, Any] {
      def apply(routes: Routes[Any]): Routes[Any] =
        routes.mapHandlers(h =>
          Handler.extracted[Any, Any] { (req, ctx, vars, scope) =>
            h.handle(req, ctx, vars, scope) match {
              case response: Response => response.addHeader("x-custom", "1")
              case halt               => halt
            }
          },
        )
    }

  private def countBody(req: Request): String =
    req.body.toChunk.length.toString

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("ExternalMiddlewareSpec")(
      test("external middleware wraps handlers and preserves the route body limit") {
        val routes =
          Routes(
            Route(
              RoutePattern(Method.POST, "/limited"),
              Handler.extracted[Any, Any] { (req, _, _, _) => Response.text(countBody(req)) },
            ).bodyLimit(8L),
          ) @@ customMiddleware
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val rejected = new RawH1Client(port)
            try {
              rejected.sendRaw("POST /limited HTTP/1.1\r\nHost: x\r\nContent-Length: 20\r\n\r\n")
              val response   = rejected.readResponse()
              val closed     = rejected.readByte()
              val rejectedOk = assertTrue(response.status == 413, closed == -1)
              val allowed    = new RawH1Client(port)
              try {
                allowed.sendRaw("POST /limited HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\n\r\nabcd")
                val allowedResponse = allowed.readResponse()
                rejectedOk && assertTrue(
                  allowedResponse.status == 200,
                  allowedResponse.bodyText == "4",
                  allowedResponse.header("x-custom").contains("1"),
                )
              } finally allowed.close()
            } finally rejected.close()
          }
        }
      },
      test("external middleware wraps routes built with Route#withHandler without losing metadata") {
        val routes =
          Routes(
            Route(
              RoutePattern(Method.POST, "/limited2"),
              Handler.extracted[Any, Any] { (req, _, _, _) => Response.text(countBody(req)) },
            ).bodyLimit(8L).withHandler(Handler.extracted[Any, Any] { (_, _, _, _) => Response.text("wrapped") }),
            Route(RoutePattern(Method.GET, "/ok"), Handler.succeed(Response.text("ok")))
              .withHandler(Handler.extracted[Any, Any] { (_, _, _, _) => Response.text("wrapped") }),
          ) @@ customMiddleware
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val rejected = new RawH1Client(port)
            try {
              rejected.sendRaw("POST /limited2 HTTP/1.1\r\nHost: x\r\nContent-Length: 20\r\n\r\n")
              val response   = rejected.readResponse()
              val closed     = rejected.readByte()
              val rejectedOk = assertTrue(response.status == 413, closed == -1)
              val client     = new RawH1Client(port)
              try {
                client.sendRaw("GET /ok HTTP/1.1\r\nHost: x\r\n\r\n")
                val response2 = client.readResponse()
                rejectedOk && assertTrue(
                  response2.status == 200,
                  response2.bodyText == "wrapped",
                  response2.header("x-custom").contains("1"),
                )
              } finally client.close()
            } finally rejected.close()
          }
        }
      },
    )
}
