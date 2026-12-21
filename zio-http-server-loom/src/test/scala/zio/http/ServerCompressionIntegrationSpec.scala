package zio.http

import java.nio.charset.StandardCharsets

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.CompressionTestSupport._
import zio.http.ResultType._

/**
 * Real loopback HTTP/1.1 + HTTP/2 response-compression integration:
 * Accept-Encoding negotiation, skip rules (threshold, existing encoding, HEAD,
 * SSE), Vary, framing, streaming bodies, error/defect responses, and
 * per-connector isolation are all exercised on the wire.
 */
object ServerCompressionIntegrationSpec extends ZIOSpecDefault {

  private val BigText: String          = "The quick brown fox jumps over the lazy dog. " * 200
  private val BigBytes: Array[Byte]    = BigText.getBytes(StandardCharsets.UTF_8)
  private val SmallText: String        = "small"
  private val SseText: String          = "data: " + ("event payload " * 200) + "\n\n"
  private val StreamBytes: Array[Byte] = {
    val bytes = new Array[Byte](200000)
    var i     = 0
    while (i < bytes.length) {
      bytes(i) = (((i * 31) ^ (i / 7)) & 0xff).toByte
      i += 1
    }
    bytes
  }

  private def boomHandler(request: Request): Response | Halt =
    throw new RuntimeException("boom")

  private val RoutesUnderTest: Routes[Any] = Routes(
    Route(
      RoutePattern(Method.GET, "/big"),
      handler { (_: Request) => responseAsResult(Response.text(Status.Ok, BigText)) },
    ),
    Route(
      RoutePattern(Method.HEAD, "/big"),
      handler { (_: Request) => responseAsResult(Response.text(Status.Ok, BigText)) },
    ),
    Route(
      RoutePattern(Method.GET, "/small"),
      handler { (_: Request) => responseAsResult(Response.text(Status.Ok, SmallText)) },
    ),
    Route(
      RoutePattern(Method.GET, "/pre"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "content-encoding" -> "br"),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/partial"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status(206),
            Headers("content-type" -> "text/plain", "content-range" -> "bytes 0-99/999"),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/range"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "content-range" -> "bytes 0-99/999"),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/no-transform"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "cache-control" -> "public, No-Transform"),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/etag"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "etag" -> "\"v1\""),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/etag-weak"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "etag" -> "W/\"v1\""),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/vary-big"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "vary" -> "Origin"),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/stream"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain"),
            Body.fromStream(streamOf(StreamBytes), ContentType.`text/plain`),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/sse"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/event-stream"),
            Body.fromString(SseText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/stale-cl"),
      handler { (_: Request) =>
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "content-length" -> "123456"),
            Body.fromString(BigText),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/error"),
      handler { (_: Request) => responseAsResult(Response.text(Status.NotFound, BigText)) },
    ),
    Route(
      RoutePattern(Method.GET, "/boom"),
      handler(boomHandler),
    ),
  )

  private val BigDefectHandler: DefectHandler = new DefectHandler {
    override def handleDefect(request: Request, throwable: Throwable): Response | Halt =
      Response.text(Status.InternalServerError, BigText)
  }

  private final case class ProtocolSetup(
    name: String,
    protocol: Protocol,
    newClient: Int => WireClient,
    isH1: Boolean,
  )

  private val H1Setup = ProtocolSetup(
    "HTTP/1.1 response compression",
    Protocol.H1C(),
    port => new RawH1CompressionClient(port),
    isH1 = true,
  )

  private val H2Setup = ProtocolSetup(
    "HTTP/2 response compression",
    Protocol.H2C(),
    port => new RawH2CompressionClient(port),
    isH1 = false,
  )

  private val DefaultCompression: Option[ResponseCompressionConfig] = Some(ResponseCompressionConfig())

  private def connectorFor(protocol: Protocol, compression: Option[ResponseCompressionConfig]): Connector =
    Connector(bind = BindAddress.localhost(0), protocol = protocol, responseCompression = compression)

  private def withServer[R](
    setup: ProtocolSetup,
    compression: Option[ResponseCompressionConfig] = DefaultCompression,
    defectHandler: DefectHandler = BigDefectHandler,
  )(use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          LoomServer(connectorFor(setup.protocol, compression))
            .withDefectHandler(defectHandler)
            .serve(RoutesUnderTest, Context.empty),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, p) => p
          case other                  => throw new AssertionError("Expected TCP binding: " + other)
        }
        use(port)
      }

  private def withSharedCleartextServer[R](
    compression: Option[ResponseCompressionConfig],
  )(use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          LoomServer(
            Connector(
              bind = BindAddress.localhost(0),
              protocol = Protocol.H1H2C(),
              negotiation = NegotiationPolicy.CleartextPreface,
              responseCompression = compression,
            ),
          ).withDefectHandler(BigDefectHandler).serve(RoutesUnderTest, Context.empty),
        ),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, p) => p
          case other                  => throw new AssertionError("Expected TCP binding: " + other)
        }
        use(port)
      }

  private def withTwoConnectors[R](
    first: Connector,
    second: Connector,
  )(use: (Int, Int) => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(LoomServer(first, second).serve(RoutesUnderTest, Context.empty)),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val ports = handle.bindings.map(_.address).map {
          case BoundAddress.Tcp(_, p) => p
          case other                  => throw new AssertionError("Expected TCP binding: " + other)
        }
        use(ports(0), ports(1))
      }

  private def responseOf(outcome: ClientOutcome): WireResponse =
    outcome match {
      case ClientOutcome.Responded(response) => response
      case other                             => throw new AssertionError("Expected a response but got " + other)
    }

  private def protocolSuite(setup: ProtocolSetup): Spec[TestEnvironment & Scope, Any] =
    suite(setup.name)(
      test("gzip round-trip sets Content-Encoding and Vary, strips Content-Length, and uses chunked H1 framing") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response        = responseOf(client.request("GET", "/big", List("accept-encoding" -> "gzip")))
              val expectedChunked =
                !setup.isH1 || response.header("transfer-encoding").exists(_.toLowerCase.contains("chunked"))
              assertTrue(
                response.status == 200,
                response.header("content-encoding").contains("gzip"),
                response.header("content-length").isEmpty,
                expectedChunked,
                response.header("vary").exists(_.toLowerCase.contains("accept-encoding")),
                new String(gunzip(response.body), StandardCharsets.UTF_8) == BigText,
              )
            } finally client.close()
          }
        }
      },
      test("deflate round-trip") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(client.request("GET", "/big", List("accept-encoding" -> "deflate")))
              assertTrue(
                response.status == 200,
                response.header("content-encoding").contains("deflate"),
                new String(inflate(response.body), StandardCharsets.UTF_8) == BigText,
              )
            } finally client.close()
          }
        }
      },
      test("honors Accept-Encoding q-values, identity, unsupported codings, and absence") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val deflatePreferred =
                responseOf(client.request("GET", "/big", List("accept-encoding" -> "gzip;q=0, deflate;q=1")))
              val higherQ          =
                responseOf(client.request("GET", "/big", List("accept-encoding" -> "gzip;q=0.4, deflate;q=0.9")))
              val tie              =
                responseOf(client.request("GET", "/big", List("accept-encoding" -> "gzip;q=0.8, deflate;q=0.8")))
              val identity         =
                responseOf(client.request("GET", "/big", List("accept-encoding" -> "identity")))
              val unsupported      =
                responseOf(client.request("GET", "/big", List("accept-encoding" -> "br")))
              val absent           = responseOf(client.request("GET", "/big"))
              assertTrue(
                deflatePreferred.header("content-encoding").contains("deflate"),
                new String(inflate(deflatePreferred.body), StandardCharsets.UTF_8) == BigText,
                higherQ.header("content-encoding").contains("deflate"),
                tie.header("content-encoding").contains("gzip"),
                new String(gunzip(tie.body), StandardCharsets.UTF_8) == BigText,
                identity.header("content-encoding").isEmpty,
                identity.bodyText == BigText,
                unsupported.header("content-encoding").isEmpty,
                unsupported.bodyText == BigText,
                absent.header("content-encoding").isEmpty,
                absent.bodyText == BigText,
              )
            } finally client.close()
          }
        }
      },
      test("skips 206, Content-Range, and no-transform responses") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val partial     = responseOf(client.request("GET", "/partial", List("accept-encoding" -> "gzip")))
              val ranged      = responseOf(client.request("GET", "/range", List("accept-encoding" -> "gzip")))
              val noTransform =
                responseOf(client.request("GET", "/no-transform", List("accept-encoding" -> "gzip")))
              assertTrue(
                partial.status == 206,
                partial.header("content-range").contains("bytes 0-99/999"),
                partial.header("content-encoding").isEmpty,
                partial.header("vary").isEmpty,
                partial.bodyText == BigText,
                ranged.status == 200,
                ranged.header("content-range").contains("bytes 0-99/999"),
                ranged.header("content-encoding").isEmpty,
                ranged.header("vary").isEmpty,
                ranged.bodyText == BigText,
                noTransform.status == 200,
                noTransform.header("cache-control").contains("public, No-Transform"),
                noTransform.header("content-encoding").isEmpty,
                noTransform.header("vary").isEmpty,
                noTransform.bodyText == BigText,
              )
            } finally client.close()
          }
        }
      },
      test("identity and absent Accept-Encoding responses still carry Vary: Accept-Encoding") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val identity     = responseOf(client.request("GET", "/big", List("accept-encoding" -> "identity")))
              val absent       = responseOf(client.request("GET", "/big"))
              val existingVary =
                responseOf(client.request("GET", "/vary-big", List("accept-encoding" -> "identity")))
              def varyValues(response: WireResponse): List[String] =
                response.headerValues("vary").flatMap(_.split(",").toList.map(_.trim.toLowerCase))
              assertTrue(
                identity.header("content-encoding").isEmpty,
                identity.bodyText == BigText,
                varyValues(identity).contains("accept-encoding"),
                absent.header("content-encoding").isEmpty,
                absent.bodyText == BigText,
                varyValues(absent).contains("accept-encoding"),
                existingVary.header("content-encoding").isEmpty,
                existingVary.bodyText == BigText,
                varyValues(existingVary).contains("origin"),
                varyValues(existingVary).count(_ == "accept-encoding") == 1,
              )
            } finally client.close()
          }
        }
      },
      test("transforming a response weakens a strong ETag but leaves weak and identity validators") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val strongGzip     = responseOf(client.request("GET", "/etag", List("accept-encoding" -> "gzip")))
              val strongIdentity =
                responseOf(client.request("GET", "/etag", List("accept-encoding" -> "identity")))
              val weakGzip       = responseOf(client.request("GET", "/etag-weak", List("accept-encoding" -> "gzip")))
              assertTrue(
                strongGzip.header("content-encoding").contains("gzip"),
                strongGzip.header("etag").contains("W/\"v1\""),
                new String(gunzip(strongGzip.body), StandardCharsets.UTF_8) == BigText,
                strongIdentity.header("content-encoding").isEmpty,
                strongIdentity.header("etag").contains("\"v1\""),
                strongIdentity.bodyText == BigText,
                weakGzip.header("content-encoding").contains("gzip"),
                weakGzip.header("etag").contains("W/\"v1\""),
              )
            } finally client.close()
          }
        }
      },
      test("skips bodies below minBodyBytes") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(client.request("GET", "/small", List("accept-encoding" -> "gzip")))
              assertTrue(
                response.status == 200,
                response.header("content-encoding").isEmpty,
                response.bodyText == SmallText,
              )
            } finally client.close()
          }
        }
      },
      test("leaves an already Content-Encoding'd response untouched") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(client.request("GET", "/pre", List("accept-encoding" -> "gzip")))
              assertTrue(
                response.status == 200,
                response.header("content-encoding").contains("br"),
                response.headerValues("content-encoding") == List("br"),
                response.bodyText == BigText,
              )
            } finally client.close()
          }
        }
      },
      test("HEAD responses are not compressed and carry no body") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(client.request("HEAD", "/big", List("accept-encoding" -> "gzip")))
              assertTrue(
                response.status == 200,
                response.header("content-encoding").isEmpty,
                response.body.isEmpty,
              )
            } finally client.close()
          }
        }
      },
      test("SSE responses are not compressed") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(client.request("GET", "/sse", List("accept-encoding" -> "gzip")))
              assertTrue(
                response.status == 200,
                response.header("content-encoding").isEmpty,
                response.bodyText == SseText,
              )
            } finally client.close()
          }
        }
      },
      test("unknown-length large streaming response is compressed incrementally and readable") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(client.request("GET", "/stream", List("accept-encoding" -> "gzip")))
              val decoded  = gunzip(response.body)
              assertTrue(
                response.status == 200,
                response.header("content-encoding").contains("gzip"),
                response.header("content-length").isEmpty,
                Chunk.fromArray(decoded) == Chunk.fromArray(StreamBytes),
              )
            } finally client.close()
          }
        }
      },
      test("strips a stale handler Content-Length") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(client.request("GET", "/stale-cl", List("accept-encoding" -> "gzip")))
              assertTrue(
                response.status == 200,
                response.header("content-encoding").contains("gzip"),
                response.header("content-length").isEmpty,
                new String(gunzip(response.body), StandardCharsets.UTF_8) == BigText,
              )
            } finally client.close()
          }
        }
      },
      test("4xx, 5xx defect, and 404 route-miss responses follow the same compression rules") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val error  = responseOf(client.request("GET", "/error", List("accept-encoding" -> "gzip")))
              val defect = responseOf(client.request("GET", "/boom", List("accept-encoding" -> "gzip")))
              val miss   = responseOf(client.request("GET", "/missing", List("accept-encoding" -> "gzip")))
              assertTrue(
                error.status == 404,
                error.header("content-encoding").contains("gzip"),
                new String(gunzip(error.body), StandardCharsets.UTF_8) == BigText,
                defect.status == 500,
                defect.header("content-encoding").contains("gzip"),
                new String(gunzip(defect.body), StandardCharsets.UTF_8) == BigText,
                miss.status == 404,
                miss.header("content-encoding").isEmpty,
              )
            } finally client.close()
          }
        }
      },
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("ServerCompressionIntegrationSpec")(
      protocolSuite(H1Setup),
      protocolSuite(H2Setup),
      test("shared cleartext H1H2C connector applies compression to both H1 and H2 connections") {
        withSharedCleartextServer(DefaultCompression) { port =>
          ZIO.attemptBlocking {
            val h1Client = new RawH1CompressionClient(port)
            val h2Client = new RawH2CompressionClient(port)
            try {
              val h1 = responseOf(h1Client.request("GET", "/big", List("accept-encoding" -> "gzip")))
              val h2 = responseOf(h2Client.request("GET", "/big", List("accept-encoding" -> "gzip")))
              assertTrue(
                h1.status == 200,
                h1.header("content-encoding").contains("gzip"),
                new String(gunzip(h1.body), StandardCharsets.UTF_8) == BigText,
                h2.status == 200,
                h2.header("content-encoding").contains("gzip"),
                new String(gunzip(h2.body), StandardCharsets.UTF_8) == BigText,
              )
            } finally {
              h1Client.close()
              h2Client.close()
            }
          }
        }
      },
      test("per-connector compression is isolated on one LoomServer (H1C compressed, H2C plain)") {
        withTwoConnectors(
          connectorFor(Protocol.H1C(), DefaultCompression),
          connectorFor(Protocol.H2C(), None),
        ) { (h1Port, h2Port) =>
          ZIO.attemptBlocking {
            val h1Client = new RawH1CompressionClient(h1Port)
            val h2Client = new RawH2CompressionClient(h2Port)
            try {
              val h1 = responseOf(h1Client.request("GET", "/big", List("accept-encoding" -> "gzip")))
              val h2 = responseOf(h2Client.request("GET", "/big", List("accept-encoding" -> "gzip")))
              assertTrue(
                h1.header("content-encoding").contains("gzip"),
                new String(gunzip(h1.body), StandardCharsets.UTF_8) == BigText,
                h2.header("content-encoding").isEmpty,
                h2.bodyText == BigText,
              )
            } finally {
              h1Client.close()
              h2Client.close()
            }
          }
        }
      },
      test("per-connector compression is isolated on one LoomServer (H1C plain, H2C compressed)") {
        withTwoConnectors(
          connectorFor(Protocol.H1C(), None),
          connectorFor(Protocol.H2C(), DefaultCompression),
        ) { (h1Port, h2Port) =>
          ZIO.attemptBlocking {
            val h1Client = new RawH1CompressionClient(h1Port)
            val h2Client = new RawH2CompressionClient(h2Port)
            try {
              val h1 = responseOf(h1Client.request("GET", "/big", List("accept-encoding" -> "gzip")))
              val h2 = responseOf(h2Client.request("GET", "/big", List("accept-encoding" -> "gzip")))
              assertTrue(
                h1.header("content-encoding").isEmpty,
                h1.bodyText == BigText,
                h2.header("content-encoding").contains("gzip"),
                new String(gunzip(h2.body), StandardCharsets.UTF_8) == BigText,
              )
            } finally {
              h1Client.close()
              h2Client.close()
            }
          }
        }
      },
    ) @@ sequential
}
