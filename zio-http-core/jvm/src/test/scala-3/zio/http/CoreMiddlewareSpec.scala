package zio.http

import zio.test._
import zio.blocks.context.{Context, IsNominalType}
import zio.blocks.scope.Scope
import zio.http.ResultType._

object CoreMiddlewareSpec extends ZIOSpecDefault {

  private val req: Request     = Request.get(URL.root)
  private val postReq: Request = Request.post(URL.root, Body.empty)

  private def mkRoute[Ctx](h: Handler[Ctx, Any]): Routes[Ctx] =
    Routes(Route(zio.blocks.endpoint.RoutePattern.GET, h))

  private def runSingle[Ctx](routes: Routes[Ctx], request: Request = req): Response | Halt =
    routes.routes.toList.head.handler.handle(request, Context.empty.asInstanceOf[Context[Ctx]], (), Scope.global)

  def spec = suite("CoreMiddleware")(
    suite("CORS")(
      test("allows request with valid origin") {
        val mw      = Middleware.cors()
        val app     = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        val corsReq = req.addHeader(Header.Origin.Value("https", "example.com", None))
        val result  = runSingle(app, corsReq)
        assertTrue(result match {
          case r: Response => r.status == Status.Ok
          case _           => false
        })
      },
      test("blocks request with invalid origin") {
        val config  = Middleware.CorsConfig(allowedOrigins = Set("https://trusted.com"))
        val mw      = Middleware.cors(config)
        val app     = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        val corsReq = req.addHeader(Header.Origin.Value("https", "evil.com", None))
        assertTrue(runSingle(app, corsReq) match {
          case r: Response => r.status == Status.Forbidden
          case _           => false
        })
      },
      test("responds to preflight OPTIONS request") {
        val mw         = Middleware.cors()
        val app        = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        val optionsReq = Request(Method.OPTIONS, URL.root, Headers.empty, Body.empty, Version.`HTTP/1.1`)
          .addHeader(Header.Origin.Value("https", "example.com", None))
          .addHeader(Header.AccessControlRequestMethod(Method.GET))
        val result     = runSingle(app, optionsReq)
        assertTrue(result match {
          case r: Response => r.status == Status.NoContent || r.status == Status.Ok
          case _           => false
        })
      },
      test("preflight with disallowed method falls through to downstream") {
        val config     = Middleware.CorsConfig(allowedMethods = Set(Method.GET, Method.POST))
        val mw         = Middleware.cors(config)
        val app        = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        val optionsReq = Request(Method.OPTIONS, URL.root, Headers.empty, Body.empty, Version.`HTTP/1.1`)
          .addHeader(Header.Origin.Value("https", "example.com", None))
          .addHeader(Header.AccessControlRequestMethod(Method.DELETE))
        val result     = runSingle(app, optionsReq)
        assertTrue(result match {
          case r: Response => r.status == Status.Ok
          case _           => false
        })
      },
    ),
    suite("requestLogging")(
      test("invokes logger for each request") {
        val log = scala.collection.mutable.ArrayBuffer[String]()
        val mw  = Middleware.requestLogging(s => log += s)
        val app = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        runSingle(app)
        assertTrue(log.nonEmpty && log.head.contains("GET"))
      },
    ),
    suite("timeout")(
      test("passes through fast requests") {
        val mw  = Middleware.timeout(zio.Duration.fromMillis(5000L))
        val app = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        assertTrue(runSingle(app) == responseAsResult(Response.text("ok")))
      },
      test("returns RequestTimeout on timeout") {
        val mw          = Middleware.timeout(zio.Duration.fromMillis(10L))
        val slowHandler = Handler.extracted[Any, Any] { (_, _, _, _) =>
          java.util.concurrent.TimeUnit.MILLISECONDS.sleep(100)
          Response.text("too late")
        }
        val app         = mkRoute[Any](slowHandler) @@ mw
        assertTrue(runSingle(app) match {
          case r: Response                                    => r.status == Status.RequestTimeout
          case Halt(Response(Status.RequestTimeout, _, _, _)) => true
          case _                                              => false
        })
      },
      test("propagates RequestBodyException instead of converting it to a 500") {
        val handler = Handler.extracted[Any, Any] { (_, _, _, _) =>
          throw RequestBodyException.Malformed("bad body")
        }
        val mw      = Middleware.timeout(zio.Duration.fromMillis(5000L))
        val app     = mkRoute[Any](handler) @@ mw
        val caught  =
          try {
            runSingle(app)
            None
          } catch {
            case error: RequestBodyException => Some(error)
          }
        assertTrue(caught.exists(_.isInstanceOf[RequestBodyException.Malformed]))
      },
    ),
    suite("flashScope")(
      test("compiles and runs") {
        implicit val isNominalTypeFlashMap: IsNominalType[Middleware.FlashMap] =
          IsNominalType.derived[Middleware.FlashMap]
        val mw                                                                 = Middleware.flashScope()
        val app = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        assertTrue(runSingle(app) match {
          case r: Response => r.status == Status.Ok
          case _           => false
        })
      },
    ),
    suite("serveDirectory")(
      test("falls through to downstream handler for non-existent file") {
        val mw     = Middleware.serveDirectory(new java.io.File("/nonexistent"))
        val app    = mkRoute[Any](Handler.succeed(Response.text("fallback"))) @@ mw
        val result = runSingle(app)
        assertTrue(result == responseAsResult(Response.text("fallback")))
      },
      test("serves a file from the directory") {
        val tmpFile = java.io.File.createTempFile("sd-test", ".html")
        try {
          java.nio.file.Files.writeString(tmpFile.toPath, "hello from serveDirectory")
          val dir = tmpFile.getParentFile.getCanonicalPath
          val mw  = Middleware.serveDirectory(new java.io.File(dir))
          val req = Request.get(URL.root.copy(path = Path(tmpFile.getName)))
          val app = mkRoute[Any](Handler.succeed(Response.text("fallback"))) @@ mw
          val ok  = runSingle(app, req) match {
            case r: Response if r.status == Status.Ok => true
            case _                                    => false
          }
          assertTrue(ok)
        } finally {
          tmpFile.delete()
        }
      },
      test("propagates RequestBodyException from the downstream handler without retrying it") {
        val calls   = new java.util.concurrent.atomic.AtomicInteger(0)
        val handler = Handler.extracted[Any, Any] { (_, _, _, _) =>
          calls.incrementAndGet()
          throw RequestBodyException.Malformed("bad body")
        }
        val mw      = Middleware.serveDirectory(new java.io.File("/nonexistent"))
        val app     = mkRoute[Any](handler) @@ mw
        val caught  =
          try {
            runSingle(app)
            None
          } catch {
            case error: RequestBodyException => Some(error)
          }
        assertTrue(
          caught.exists(_.isInstanceOf[RequestBodyException.Malformed]),
          calls.get() == 1,
        )
      },
      test("does not retry a downstream handler that throws IOException") {
        val calls   = new java.util.concurrent.atomic.AtomicInteger(0)
        val handler = Handler.extracted[Any, Any] { (_, _, _, _) =>
          calls.incrementAndGet()
          throw new java.io.IOException("handler io failure")
        }
        val mw      = Middleware.serveDirectory(new java.io.File("/nonexistent"))
        val app     = mkRoute[Any](handler) @@ mw
        val caught  =
          try {
            runSingle(app)
            None
          } catch {
            case error: java.io.IOException => Some(error)
          }
        assertTrue(caught.exists(_.getMessage == "handler io failure"), calls.get() == 1)
      },
    ),
    suite("serveResources")(
      test("falls through to downstream handler for non-existent resource") {
        val mw     = Middleware.serveResources(Path("public"))
        val app    = mkRoute[Any](Handler.succeed(Response.text("fallback"))) @@ mw
        val result = runSingle(app)
        assertTrue(result == responseAsResult(Response.text("fallback")))
      },
      test("serves an embedded resource") {
        val mw   = Middleware.serveResources(Path.empty)
        val path = "zio/http/Middleware.class"
        val req  = Request.get(URL.root.copy(path = Path(path)))
        val app  = mkRoute[Any](Handler.succeed(Response.text("fallback"))) @@ mw
        val ok   = runSingle(app, req) match {
          case r: Response if r.status == Status.Ok => true
          case _                                    => false
        }
        assertTrue(ok)
      },
      test("does not retry a downstream handler that throws IOException") {
        val calls   = new java.util.concurrent.atomic.AtomicInteger(0)
        val handler = Handler.extracted[Any, Any] { (_, _, _, _) =>
          calls.incrementAndGet()
          throw new java.io.IOException("downstream io")
        }
        val mw      = Middleware.serveResources(Path("public"))
        val app     = mkRoute[Any](handler) @@ mw
        val req     = Request.get(URL.root.copy(path = Path("missing"))).addHeader("Host", "example.com")
        val caught  =
          try {
            runSingle(app, req)
            None
          } catch {
            case error: java.io.IOException => Some(error)
          }
        assertTrue(caught.exists(_.getMessage == "downstream io"), calls.get() == 1)
      },
    ),
    suite("signCookies")(
      test("passes through requests without cookies") {
        val mw  = Middleware.signCookies("test-secret-test-secret-test-secret!")
        val app = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        assertTrue(runSingle(app) == responseAsResult(Response.text("ok")))
      },
      test("passes through request with unsigned cookie") {
        val req = Request.get(URL.root).addHeader("Cookie", "session=abc123")
        val mw  = Middleware.signCookies("test-secret-test-secret-test-secret!")
        val app = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        assertTrue(runSingle(app, req) == responseAsResult(Response.text("ok")))
      },
      test("passes through request with tampered signed cookie") {
        val req = Request.get(URL.root).addHeader("Cookie", "session=realvalue.tampered")
        val mw  = Middleware.signCookies("test-secret-test-secret-test-secret!")
        val app = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        assertTrue(runSingle(app, req) == responseAsResult(Response.text("ok")))
      },
      test("accepts request with valid signed cookie") {
        val mac     = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(
          new javax.crypto.spec.SecretKeySpec("test-secret-test-secret-test-secret!".getBytes("UTF-8"), "HmacSHA256"),
        )
        val sig     = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(
          mac.doFinal("session=abc123".getBytes("UTF-8")),
        )
        val signed  = s"abc123.$sig"
        val req     = Request.get(URL.root).addHeader("Cookie", s"session=$signed")
        val mw      = Middleware.signCookies("test-secret-test-secret-test-secret!")
        val handler = Handler.extracted[Any, Any] { (req2, _, _, _) =>
          val cookieVal = req2.cookies.find(_.name == "session").map(_.value).getOrElse("")
          Response.text(cookieVal)
        }
        val app     = mkRoute[Any](handler) @@ mw
        val result  = runSingle(app, req)
        assertTrue(result == responseAsResult(Response.text("abc123")))
      },
      test("signs outgoing cookies and keeps response intact") {
        val mw     = Middleware.signCookies("test-secret-test-secret-test-secret!")
        val app    = mkRoute[Any](Handler.succeed(Response.text("ok"))) @@ mw
        val result = runSingle(app)
        assertTrue(result match {
          case r: Response => r.status == Status.Ok
          case _           => false
        })
      },
      test("removes all cookies when none verify") {
        val req     = Request.get(URL.root).addHeader("Cookie", "session=bad1; token=bad2")
        val mw      = Middleware.signCookies("test-secret-test-secret-test-secret!")
        val handler = Handler.extracted[Any, Any] { (req2, _, _, _) =>
          Response.text(req2.cookies.size.toString)
        }
        val app     = mkRoute[Any](handler) @@ mw
        assertTrue(runSingle(app, req) == responseAsResult(Response.text("0")))
      },
      test("removes invalid cookies while keeping valid ones") {
        // Create a valid signed cookie
        val mac         = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(
          new javax.crypto.spec.SecretKeySpec("test-secret-test-secret-test-secret!".getBytes("UTF-8"), "HmacSHA256"),
        )
        val sig         = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(
          mac.doFinal("session=validValue".getBytes("UTF-8")),
        )
        val validCookie = s"session=validValue.$sig"
        // Mix valid + invalid cookies
        val req         = Request.get(URL.root).addHeader("Cookie", s"$validCookie; tampered=bad")
        val mw          = Middleware.signCookies("test-secret-test-secret-test-secret!")
        val handler     = Handler.extracted[Any, Any] { (req2, _, _, _) =>
          Response.text(req2.cookies.size.toString)
        }
        val app         = mkRoute[Any](handler) @@ mw
        assertTrue(runSingle(app, req) == responseAsResult(Response.text("1")))
      },
    ),
    suite("responseDump")(
      test("logs streaming body content on completion") {
        val log    = scala.collection.mutable.ArrayBuffer[String]()
        val mw     = Middleware.responseDump(logger = s => log += s, includeBody = true)
        val stream = zio.blocks.streams.Stream
          .fromInputStream(new java.io.ByteArrayInputStream("hello-stream".getBytes))
          .catchAll(t => zio.blocks.streams.Stream.die(t))
        val body   = Body.fromStream(stream)
        val resp   = Response(Status.Ok, Headers.empty, body)
        val app    = mkRoute[Any](Handler.succeed(resp)) @@ mw
        val result = runSingle(app)
        result match {
          case r: Response =>
            val consumed = r.body.text
            assertTrue(consumed == "hello-stream") &&
            assertTrue(log.exists(_.contains("hello-stream")))
          case _           => assertTrue(false)
        }
      },
      test("logs request streaming body content on completion") {
        val log     = scala.collection.mutable.ArrayBuffer[String]()
        val mw      = Middleware.requestDump(logger = s => log += s, includeBody = true)
        val stream  = zio.blocks.streams.Stream
          .fromInputStream(new java.io.ByteArrayInputStream("req-stream-body".getBytes))
          .catchAll(t => zio.blocks.streams.Stream.die(t))
        val body    = Body.fromStream(stream)
        val req     = Request.post(URL.root, body)
        var seen    = ""
        val handler = Handler.extracted[Any, Any] { (r, _, _, _) =>
          seen = r.body.text
          Response.text("ok")
        }
        val app     = mkRoute[Any](handler) @@ mw
        val _       = runSingle(app, req)
        assertTrue(seen == "req-stream-body") &&
        assertTrue(log.exists(_.contains("req-stream-body")))
      },
    ),
  )
}
