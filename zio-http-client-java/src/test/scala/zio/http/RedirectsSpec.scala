package zio.http

import java.io.IOException
import java.nio.charset.StandardCharsets

import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.streams.Stream
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

/**
 * Redirect-following behavior shared by every JVM client leg.
 *
 * Real [[LoomServer]] routes exercise the public wire path for H2C
 * ([[LoomH2ClientDriver]] / [[PooledLoomH2Client]]) and H1C ([[JavaH2Client]] /
 * its h11 leg): all five redirect statuses, relative/absolute `Location`,
 * POST->GET body/header dropping, 307/308 body preservation and non-replayable
 * rejection, HEAD preservation, missing/invalid `Location`, `maxRedirects`,
 * `followRedirects = false`, cross-origin sensitive-header stripping, and pool
 * slot release after draining redirect bodies (including cap enforcement).
 */
object RedirectsSpec extends ZIOSpecDefault {

  private val BigRedirectBody: Array[Byte] = Array.fill(8192)(0x41.toByte)

  def spec = suite("RedirectsSpec")(
    test("LoomH2ClientDriver follows 301/302/303/307/308 relative redirects to the final response") {
      withLoomServer(redirectRoutes()) { port =>
        val driver  = LoomH2ClientDriver(ClientConfig())
        val results = List("/start-301", "/start-302", "/start-303", "/start-307", "/start-308").map { path =>
          val response = driver.send(Request.get(absUrl(s"http://127.0.0.1:$port$path")))
          (response.status, textOf(response))
        }
        assertTrue(results.forall { case (status, body) => status == Status.Ok && body == "final-ok" })
      }
    },
    test("LoomH2ClientDriver resolves a path-relative Location with query against the current URL") {
      withLoomServer(redirectRoutes()) { port =>
        val response = LoomH2ClientDriver(ClientConfig())
          .send(Request.get(absUrl(s"http://127.0.0.1:$port/dir/start")))
        assertTrue(response.status == Status.Ok, textOf(response) == "relative-next:1")
      }
    },
    test("PooledLoomH2Client follows a redirect, drains its body, and releases the pool slot") {
      withLoomServer(redirectRoutes()) { port =>
        val pool = PooledLoomH2Client(ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)))
        try {
          val first     = pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/pool-redirect")))
          val firstBody = textOf(first)
          val after     = pool.stats
          val next      = pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/ok")))
          val nextBody  = textOf(next)
          val finalStat = pool.stats
          assertTrue(
            first.status == Status.Ok,
            firstBody == "final-ok",
            after.checkedOut == 0,
            after.idle >= 1,
            next.status == Status.Ok,
            nextBody == "pool-ok",
            finalStat.checkedOut == 0,
          )
        } finally pool.close()
      }
    },
    test("PooledLoomH2Client caps a redirect response drain and still releases the slot") {
      withLoomServer(redirectRoutes()) { port =>
        val pool = PooledLoomH2Client(
          ClientConfig(
            maxResponseBodySize = 4096L,
            pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
          ),
        )
        try {
          val error    =
            try {
              pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/pool-big-redirect")))
              None
            } catch {
              case failure: Throwable => Some(failure)
            }
          val stats    = pool.stats
          val next     = pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/ok")))
          val nextBody = textOf(next)
          assertTrue(
            error.exists(_.isInstanceOf[ResponseBodyTooLarge]),
            stats.checkedOut == 0,
            next.status == Status.Ok,
            nextBody == "pool-ok",
          )
        } finally pool.close()
      }
    },
    test("JavaH2Client and its h11 leg follow redirects over HTTP/1.1 with JDK redirects disabled") {
      withLoomServer(redirectRoutes(), Protocol.H1C()) { port =>
        val url    = absUrl(s"http://127.0.0.1:$port/start-302")
        val client = JavaH2Client(ClientConfig())
        val h11    = JavaH2Client.h11(ClientConfig())
        val a      = client.send(Request.get(url))
        val aBody  = textOf(a)
        val b      = h11.send(Request.get(url))
        val bBody  = textOf(b)
        assertTrue(
          a.status == Status.Ok,
          aBody == "final-ok",
          b.status == Status.Ok,
          bBody == "final-ok",
        )
      }
    },
    test("followRedirects=false returns the original 302 on Loom legs") {
      withLoomServer(redirectRoutes()) { port =>
        val config = ClientConfig(followRedirects = false)
        val url    = absUrl(s"http://127.0.0.1:$port/start-302-body")
        val driver = LoomH2ClientDriver(config)
        val dResp  = driver.send(Request.get(url))
        val dBody  = textOf(dResp)
        val pool   = PooledLoomH2Client(config)
        try {
          val pResp = pool.send(Request.get(url))
          val pBody = textOf(pResp)
          assertTrue(
            dResp.status == Status.Found,
            dBody == "redirect-body",
            pResp.status == Status.Found,
            pBody == "redirect-body",
          )
        } finally pool.close()
      }
    },
    test("followRedirects=false keeps the raw 302 on the JDK h1.1 leg") {
      withLoomServer(redirectRoutes(), Protocol.H1C()) { port =>
        val client   = JavaH2Client.h11(ClientConfig(followRedirects = false))
        val response = client.send(Request.get(absUrl(s"http://127.0.0.1:$port/start-302-body")))
        assertTrue(response.status == Status.Found, textOf(response) == "redirect-body")
      }
    },
    test("301/302/303 POST redirects switch to GET and drop body/content-length/content-type") {
      withLoomServer(redirectRoutes()) { port =>
        val driver   = LoomH2ClientDriver(ClientConfig())
        val base     = s"http://127.0.0.1:$port"
        val observed = List("/post-301", "/post-302", "/post-303").map { path =>
          val request  =
            Request.post(absUrl(base + path), Body.fromString("payload")).addHeader("content-type", "text/plain")
          val response = driver.send(request)
          (response.status, textOf(response))
        }
        assertTrue(observed.forall { case (status, body) =>
          status == Status.Ok &&
          body.startsWith("method=GET;body=;content-length=-;content-type=-")
        })
      }
    },
    test("301/302/303 POST redirects drop body-specific headers and preserve required headers") {
      val bodyHeaders = List(
        "content-length",
        "content-type",
        "content-encoding",
        "content-md5",
        "transfer-encoding",
        "expect",
        "trailer",
        "trailers",
      )
      val results     = List(Status.MovedPermanently, Status.Found, Status.SeeOther).map { status =>
        var followed: Request = null
        var hop               = 0
        val original          = Request
          .post(absUrl("http://example.test/post-headers"), Body.fromString("payload"))
          .addHeader("host", "example.test")
          .addHeader("content-type", "text/plain")
          .addHeader("content-length", "7")
          .addHeader("content-encoding", "gzip")
          .addHeader("content-md5", "XrY7u+Ae7tCTyyK7j1rNww==")
          .addHeader("transfer-encoding", "chunked")
          .addHeader("expect", "100-continue")
          .addHeader("trailer", "x-checksum")
          .addHeader("trailers", "x-checksum-2")
          .addHeader("authorization", "Bearer KEEP")
          .addHeader("x-keep", "keep-me")
        val response          = Redirects.follow(
          original,
          ClientConfig(),
          request => {
            if (hop == 0) {
              hop += 1
              Response(status = status, headers = Headers("location" -> "/next"))
            } else {
              followed = request
              Response.text("final-ok")
            }
          },
        )
        val leftover          = bodyHeaders.filter(name => headerOrDash(followed, name) != "-")
        response.status == Status.Ok &&
        followed != null &&
        followed.method == Method.GET &&
        bodyText(followed.body).isEmpty &&
        leftover.isEmpty &&
        headerOrDash(followed, "host") == "example.test" &&
        headerOrDash(followed, "authorization") == "Bearer KEEP" &&
        headerOrDash(followed, "x-keep") == "keep-me"
      }
      assertTrue(results.forall(identity))
    },
    test("307/308 POST redirects preserve method, body and content-type") {
      withLoomServer(redirectRoutes()) { port =>
        val driver   = LoomH2ClientDriver(ClientConfig())
        val base     = s"http://127.0.0.1:$port"
        val observed = List("/post-307", "/post-308").map { path =>
          val request  =
            Request.post(absUrl(base + path), Body.fromString("payload")).addHeader("content-type", "text/plain")
          val response = driver.send(request)
          (response.status, textOf(response))
        }
        assertTrue(observed.forall { case (status, body) =>
          status == Status.Ok &&
          body.startsWith("method=POST;body=payload;") &&
          body.contains(";content-type=text/plain;")
        })
      }
    },
    test("307 redirect with a non-replayable body fails with a descriptive IOException") {
      withLoomServer(redirectRoutes()) { port =>
        val body    = Body.fromStream(
          Stream.unfold(0) { index =>
            if (index < 7) Some(("payload".charAt(index).toByte, index + 1)) else None
          },
        )
        val request = Request.post(absUrl(s"http://127.0.0.1:$port/post-307"), body)
        val failure =
          try {
            LoomH2ClientDriver(ClientConfig()).send(request)
            None
          } catch {
            case error: Throwable => Some(error)
          }
        assertTrue(
          failure.exists(error => error.isInstanceOf[IOException] && error.getMessage.contains("not replayable")),
        )
      }
    },
    test("HEAD stays HEAD across a 303 redirect") {
      withLoomServer(redirectRoutes()) { port =>
        val request  = Request(
          Method.HEAD,
          absUrl(s"http://127.0.0.1:$port/head-start"),
          Headers.empty,
          Body.empty,
          Version.`HTTP/1.1`,
        )
        val response = LoomH2ClientDriver(ClientConfig()).send(request)
        val seen     = response.headers.rawGet("x-seen-method").toOption
        assertTrue(response.status == Status.Ok, seen.contains("HEAD"))
      }
    },
    test("missing or blank Location returns the original response") {
      withLoomServer(redirectRoutes()) { port =>
        val driver  = LoomH2ClientDriver(ClientConfig())
        val missing = driver.send(Request.get(absUrl(s"http://127.0.0.1:$port/missing-location")))
        val mBody   = textOf(missing)
        val blank   = driver.send(Request.get(absUrl(s"http://127.0.0.1:$port/blank-location")))
        val bBody   = textOf(blank)
        assertTrue(
          missing.status == Status.Found,
          mBody == "missing-location-body",
          blank.status == Status.Found,
          bBody == "blank-location-body",
        )
      }
    },
    test("malformed and hostless Location fail with descriptive IOException") {
      withLoomServer(redirectRoutes()) { port =>
        val driver   = LoomH2ClientDriver(ClientConfig())
        val base     = s"http://127.0.0.1:$port"
        val invalid  = captureFailure(driver.send(Request.get(absUrl(s"$base/invalid-location"))))
        val hostless = captureFailure(driver.send(Request.get(absUrl(s"$base/hostless-location"))))
        assertTrue(
          invalid.exists(error =>
            error.isInstanceOf[IOException] && error.getMessage.contains("Invalid redirect Location"),
          ),
          hostless.exists(error =>
            error.isInstanceOf[IOException] && error.getMessage.contains(
              "does not resolve to an absolute URL with a host",
            ),
          ),
        )
      }
    },
    test("maxRedirects exceeded fails with IOException and releases the pooled slot cleanly") {
      withLoomServer(redirectRoutes()) { port =>
        val pool = PooledLoomH2Client(
          ClientConfig(
            maxRedirects = 2,
            pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
          ),
        )
        try {
          val failure  =
            captureFailure(pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/loop"))))
          val stats    = pool.stats
          val next     = pool.send(Request.get(absUrl(s"http://127.0.0.1:$port/ok")))
          val nextBody = textOf(next)
          assertTrue(
            failure.exists(error => error.isInstanceOf[IOException] && error.getMessage.contains("maxRedirects")),
            stats.checkedOut == 0,
            next.status == Status.Ok,
            nextBody == "pool-ok",
          )
        } finally pool.close()
      }
    },
    test("cross-origin redirect strips sensitive headers while same-origin preserves them") {
      withLoomServer(targetRoutes()) { portB =>
        withLoomServer(redirectRoutes(Some(s"http://127.0.0.1:$portB/target"))) { portA =>
          val driver   = LoomH2ClientDriver(ClientConfig())
          val same     = Request
            .get(absUrl(s"http://127.0.0.1:$portA/same-start"))
            .addHeader("authorization", "Bearer SAME")
            .addHeader("proxy-authorization", "Basic SAME-PROXY")
            .addHeader("cookie", "sid=same")
            .addHeader("x-trace", "trace-same")
          val sameBody = textOf(driver.send(same))

          val cross     = Request
            .get(absUrl(s"http://127.0.0.1:$portA/cross-start"))
            .addHeader("authorization", "Bearer TOKEN-SECRET")
            .addHeader("proxy-authorization", "Basic CROSS-PROXY")
            .addHeader("cookie", "sid=cross")
            .addHeader("x-trace", "trace-cross")
          val crossBody = textOf(driver.send(cross))

          assertTrue(
            sameBody.contains("authorization=Bearer SAME"),
            sameBody.contains("proxy-authorization=Basic SAME-PROXY"),
            sameBody.contains("cookie=sid=same"),
            sameBody.contains("x-trace=trace-same"),
            crossBody.contains("authorization=-"),
            crossBody.contains("proxy-authorization=-"),
            crossBody.contains("cookie=-"),
            crossBody.contains("x-trace=trace-cross"),
            !crossBody.contains("TOKEN-SECRET"),
            !crossBody.contains("CROSS-PROXY"),
          )
        }
      }
    },
    test("JavaH2Client switches POST to GET on 302 and preserves POST body on 307") {
      withLoomServer(redirectRoutes(), Protocol.H1C()) { port =>
        val client   = JavaH2Client.h11(ClientConfig())
        val base     = s"http://127.0.0.1:$port"
        val getReq   = Request
          .post(absUrl(s"$base/post-302"), Body.fromString("payload"))
          .addHeader("content-type", "text/plain")
        val getResp  = client.send(getReq)
        val getBody  = textOf(getResp)
        val postReq  = Request
          .post(absUrl(s"$base/post-307"), Body.fromString("payload"))
          .addHeader("content-type", "text/plain")
        val postResp = client.send(postReq)
        val postBody = textOf(postResp)
        assertTrue(
          getResp.status == Status.Ok,
          getBody.startsWith("method=GET;body=;content-length=-;content-type=-"),
          postResp.status == Status.Ok,
          postBody.startsWith("method=POST;body=payload;"),
          postBody.contains(";content-type=text/plain;"),
        )
      }
    },
  ) @@ sequential

  private def redirectRoutes(crossLocation: Option[String] = None): Routes[Any] =
    Routes(
      route(Method.GET, "/start-301")(_ => redirect(Status.MovedPermanently, "/final")),
      route(Method.GET, "/start-302")(_ => redirect(Status.Found, "/final")),
      route(Method.GET, "/start-303")(_ => redirect(Status.SeeOther, "/final")),
      route(Method.GET, "/start-307")(_ => redirect(Status.TemporaryRedirect, "/final")),
      route(Method.GET, "/start-308")(_ => redirect(Status.PermanentRedirect, "/final")),
      route(Method.GET, "/start-302-body")(_ => redirect(Status.Found, "/final", Body.fromString("redirect-body"))),
      route(Method.GET, "/dir/start")(_ => redirect(Status.Found, "next?x=1")),
      route(Method.GET, "/dir/next")(request =>
        Response.text("relative-next:" + request.url.queryParams.getFirst("x").getOrElse("-")),
      ),
      route(Method.GET, "/final")(_ => Response.text("final-ok")),
      route(Method.GET, "/ok")(_ => Response.text("pool-ok")),
      route(Method.GET, "/pool-redirect")(_ =>
        redirect(Status.Found, "/final", Body.fromString("redirect-drain-body")),
      ),
      route(Method.GET, "/pool-big-redirect")(_ => redirect(Status.Found, "/final", Body.fromArray(BigRedirectBody))),
      route(Method.GET, "/loop")(_ => redirect(Status.Found, "/loop", Body.fromString("loop-body"))),
      route(Method.GET, "/missing-location")(_ =>
        Response(status = Status.Found, body = Body.fromString("missing-location-body")),
      ),
      route(Method.GET, "/blank-location")(_ =>
        Response(
          status = Status.Found,
          headers = Headers("location" -> "   "),
          body = Body.fromString("blank-location-body"),
        ),
      ),
      route(Method.GET, "/invalid-location")(_ => redirect(Status.Found, "http://127.0.0.1:99999/x")),
      route(Method.GET, "/hostless-location")(_ => redirect(Status.Found, "http:///no-host")),
      route(Method.GET, "/head-start")(_ => redirect(Status.SeeOther, "/head-final")),
      route(Method.GET, "/head-final")(request =>
        Response(status = Status.Ok).addHeader("x-seen-method", request.method.name),
      ),
      route(Method.POST, "/post-301")(_ => redirect(Status.MovedPermanently, "/echo-get")),
      route(Method.POST, "/post-302")(_ => redirect(Status.Found, "/echo-get")),
      route(Method.POST, "/post-303")(_ => redirect(Status.SeeOther, "/echo-get")),
      route(Method.GET, "/echo-get")(request => Response.text(describe(request))),
      route(Method.POST, "/post-307")(_ => redirect(Status.TemporaryRedirect, "/echo-post")),
      route(Method.POST, "/post-308")(_ => redirect(Status.PermanentRedirect, "/echo-post")),
      route(Method.POST, "/echo-post")(request => Response.text(describe(request))),
      route(Method.GET, "/same-start")(_ => redirect(Status.Found, "/same-target")),
      route(Method.GET, "/same-target")(request => Response.text(describe(request))),
      route(Method.GET, "/cross-start")(_ =>
        crossLocation match {
          case Some(location) => redirect(Status.Found, location, Body.fromString("cross-body"))
          case None           => Response.text("no-cross-target")
        },
      ),
    )

  private def targetRoutes(): Routes[Any] =
    Routes(
      route(Method.GET, "/target")(request => Response.text(describe(request))),
      route(Method.GET, "/ok")(_ => Response.text("target-ok")),
    )

  private def route(method: Method, path: String)(f: Request => Response): Route[Any] =
    Route(RoutePattern(method, path), handler { (request: Request) => responseAsResult(f(request)) })

  private def redirect(status: Status, location: String, body: Body = Body.empty): Response =
    Response(status = status, headers = Headers("location" -> location), body = body)

  private def describe(request: Request): String =
    s"method=${request.method.name};" +
      s"body=${bodyText(request.body)};" +
      s"content-length=${headerOrDash(request, "content-length")};" +
      s"content-type=${headerOrDash(request, "content-type")};" +
      s"authorization=${headerOrDash(request, "authorization")};" +
      s"proxy-authorization=${headerOrDash(request, "proxy-authorization")};" +
      s"cookie=${headerOrDash(request, "cookie")};" +
      s"x-trace=${headerOrDash(request, "x-trace")}"

  private def headerOrDash(request: Request, name: String): String =
    request.headers.rawGet(name).toOption.getOrElse("-")

  private def bodyText(body: Body): String =
    new String(body.toArray, StandardCharsets.UTF_8)

  private def textOf(response: Response): String =
    bodyText(response.body)

  private def captureFailure(thunk: => Response): Option[Throwable] =
    try {
      thunk
      None
    } catch {
      case failure: Throwable => Some(failure)
    }

  private def absUrl(raw: String): URL =
    URL.parse(raw).fold(err => throw new IllegalArgumentException("Invalid test URL: " + err), identity)

  private def withLoomServer(routes: Routes[Any], protocol: Protocol = Protocol.H2C())(
    use: Int => TestResult,
  ): TestResult = {
    val handle =
      LoomServer(Connector(bind = BindAddress.localhost(0), protocol = protocol)).serve(routes, Context.empty)
    try {
      val port = handle.bindings.head.address match {
        case BoundAddress.Tcp(_, value) => value
        case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
      }
      use(port)
    } finally handle.shutdownAndWait()
  }
}
