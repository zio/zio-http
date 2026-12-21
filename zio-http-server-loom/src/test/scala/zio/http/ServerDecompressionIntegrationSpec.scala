package zio.http

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.CompressionTestSupport._
import zio.http.ResultType._
import zio.http.h2.H2Error

/**
 * Real loopback HTTP/1.1 + HTTP/2 request-decompression integration: gzip and
 * deflate decoded bodies reach the handler byte-identically, streaming and
 * chunked uploads stay lazy, strict unknown encodings yield 415 without
 * invoking the handler, non-strict unknown encodings pass through, malformed or
 * oversized bodies map to the transport-specific outcomes (H1 400/413 and
 * close; H2 per-stream reset with the connection surviving), and decompression
 * configuration is isolated per connector.
 */
object ServerDecompressionIntegrationSpec extends ZIOSpecDefault {

  private val Payload: String           = """{"message":"hello compressed world","items":[1,2,3,4,5]}"""
  private val PayloadBytes: Array[Byte] = Payload.getBytes(StandardCharsets.UTF_8)

  private val RoutesUnderTest: Routes[Any] = Routes(
    Route(
      RoutePattern(Method.POST, "/echo"),
      handler { (req: Request) =>
        val bytes = req.body.toChunk
        responseAsResult(
          Response(
            Status.Ok,
            Headers("content-type" -> "application/octet-stream"),
            Body.fromChunk(bytes, ContentType.`application/octet-stream`),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.POST, "/forward"),
      handler { (req: Request) => responseAsResult(Response(Status.Ok, body = req.body)) },
    ),
    Route(
      RoutePattern(Method.POST, "/inspect"),
      handler { (req: Request) =>
        responseAsResult(
          Response.text(
            s"${req.headers.has("content-encoding")}:${req.headers.has("content-length")}:" +
              req.headers.rawGet("content-type").toOption.getOrElse("none"),
          ),
        )
      },
    ),
    Route(
      RoutePattern(Method.GET, "/ok"),
      handler { (_: Request) => responseAsResult(Response.text("ok")) },
    ),
  )

  private final case class ProtocolSetup(
    name: String,
    protocol: Protocol,
    newClient: Int => WireClient,
    isH1: Boolean,
  )

  private val H1Setup = ProtocolSetup(
    "HTTP/1.1 request decompression",
    Protocol.H1C(),
    port => new RawH1CompressionClient(port),
    isH1 = true,
  )

  private val H2Setup = ProtocolSetup(
    "HTTP/2 request decompression",
    Protocol.H2C(),
    port => new RawH2CompressionClient(port),
    isH1 = false,
  )

  private val DefaultStrict: RequestDecompression = RequestDecompression.Strict()

  private def withServer[R](
    setup: ProtocolSetup,
    config: RequestDecompression = DefaultStrict,
    routes: Routes[Any] = RoutesUnderTest,
    prefetch: Long = Connector.DefaultPrefetchThresholdBytes,
    maxRequestBodySize: Long = Connector.DefaultMaxRequestBodySize,
  )(use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          LoomServer(
            Connector(
              bind = BindAddress.localhost(0),
              protocol = setup.protocol,
              requestDecompression = config,
              prefetchThresholdBytes = prefetch,
              maxRequestBodySize = maxRequestBodySize,
            ),
          ).serve(routes, Context.empty),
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
    config: RequestDecompression,
  )(use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(
          LoomServer(
            Connector(
              bind = BindAddress.localhost(0),
              protocol = Protocol.H1H2C(),
              negotiation = NegotiationPolicy.CleartextPreface,
              requestDecompression = config,
            ),
          ).serve(RoutesUnderTest, Context.empty),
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

  private def compressedRequest(
    client: WireClient,
    encoding: String,
    compressed: Array[Byte],
    path: String = "/echo",
    chunked: Boolean = false,
  ): ClientOutcome = {
    val headers =
      List("content-type" -> "application/json", "content-encoding" -> encoding)
    if (!chunked)
      client.request(
        "POST",
        path,
        headers,
        Seq(Chunk.fromArray(compressed)),
        declaredLength = Some(compressed.length.toLong),
      )
    else {
      val chunkSize = math.max(1, compressed.length / 3)
      val chunks    = compressed.grouped(chunkSize).map(Chunk.fromArray).toSeq
      client.request("POST", path, headers, chunks, declaredLength = None)
    }
  }

  private def protocolSuite(setup: ProtocolSetup): Spec[TestEnvironment & Scope, Any] =
    suite(setup.name)(
      test("gzip and deflate request bodies round-trip to the handler byte-identically") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val gzipOut    = responseOf(compressedRequest(client, "gzip", gzip(PayloadBytes)))
              val deflateOut = responseOf(compressedRequest(client, "deflate", deflate(PayloadBytes)))
              assertTrue(
                gzipOut.status == 200,
                gzipOut.body == Chunk.fromArray(PayloadBytes),
                deflateOut.status == 200,
                deflateOut.body == Chunk.fromArray(PayloadBytes),
              )
            } finally client.close()
          }
        }
      },
      test("decoded requests drop Content-Encoding and Content-Length but preserve Content-Type") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(compressedRequest(client, "gzip", gzip(PayloadBytes), path = "/inspect"))
              assertTrue(
                response.status == 200,
                response.bodyText == "false:false:application/json",
              )
            } finally client.close()
          }
        }
      },
      test("chunked compressed uploads (multiple chunks / DATA frames) decode correctly") {
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val payload  = PayloadBytes ++ PayloadBytes ++ PayloadBytes
              val response = responseOf(compressedRequest(client, "gzip", gzip(payload), chunked = true))
              assertTrue(
                response.status == 200,
                response.body == Chunk.fromArray(payload),
              )
            } finally client.close()
          }
        }
      },
      test("streaming decompressed body can be forwarded as the response and keeps the connection usable") {
        withServer(setup, prefetch = 0L) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val compressed = gzip(PayloadBytes)
              val chunkSize  = math.max(1, compressed.length / 3)
              val chunks     = compressed.grouped(chunkSize).map(Chunk.fromArray).toSeq
              val forwarded  = responseOf(
                client.request(
                  "POST",
                  "/forward",
                  List("content-type" -> "application/json", "content-encoding" -> "gzip"),
                  chunks,
                  declaredLength = None,
                ),
              )
              val sibling    = responseOf(client.request("GET", "/ok"))
              assertTrue(
                forwarded.status == 200,
                forwarded.body == Chunk.fromArray(PayloadBytes),
                sibling.status == 200,
                sibling.bodyText == "ok",
              )
            } finally client.close()
          }
        }
      },
      test("Strict rejects an unknown Content-Encoding with 415 without invoking the handler") {
        val invoked = new AtomicBoolean(false)
        val routes  = Routes(
          Route(
            RoutePattern(Method.POST, "/flag"),
            handler { (_: Request) =>
              invoked.set(true)
              responseAsResult(Response.text("handler-ran"))
            },
          ),
        )
        withServer(setup, routes = routes) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val response = responseOf(compressedRequest(client, "br", gzip(PayloadBytes), path = "/flag"))
              assertTrue(
                response.status == 415,
                !invoked.get(),
                response.bodyText.contains("Unsupported Content-Encoding"),
              )
            } finally client.close()
          }
        }
      },
      test("NonStrict passes an unknown Content-Encoding through unchanged") {
        withServer(setup, config = RequestDecompression.NonStrict()) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val raw       = "raw-unknown-encoding-bytes".getBytes(StandardCharsets.UTF_8)
              val echoed    = responseOf(
                client.request(
                  "POST",
                  "/echo",
                  List("content-type" -> "application/octet-stream", "content-encoding" -> "br"),
                  Seq(Chunk.fromArray(raw)),
                  declaredLength = Some(raw.length.toLong),
                ),
              )
              val inspected = responseOf(
                client.request(
                  "POST",
                  "/inspect",
                  List("content-type" -> "application/octet-stream", "content-encoding" -> "br"),
                  Seq(Chunk.fromArray(raw)),
                  declaredLength = Some(raw.length.toLong),
                ),
              )
              assertTrue(
                echoed.status == 200,
                echoed.body == Chunk.fromArray(raw),
                inspected.status == 200,
                inspected.bodyText == "true:true:application/octet-stream",
              )
            } finally client.close()
          }
        }
      },
      test(
        "corrupt or truncated gzip maps to 400/close on H1 and a PROTOCOL_ERROR reset on H2 with connection survival",
      ) {
        val goodGzip  = gzip(PayloadBytes)
        val corrupt   = goodGzip.clone()
        corrupt(12) = (corrupt(12) ^ 0xff).toByte
        val truncated = goodGzip.dropRight(5)
        val payloads  = List("corrupt" -> corrupt, "truncated" -> truncated)
        withServer(setup) { port =>
          ZIO.attemptBlocking {
            val results = payloads.map { case (_, bytes) =>
              val client = setup.newClient(port)
              try {
                val outcome = compressedRequest(client, "gzip", bytes)
                if (setup.isH1) {
                  val response = responseOf(outcome)
                  val closed   = client.readByte() == -1
                  response.status == 400 && closed
                } else {
                  val reset   = outcome match {
                    case ClientOutcome.Reset(code) => code == H2Error.Code.PROTOCOL_ERROR
                    case other                     => false
                  }
                  val sibling = responseOf(client.request("GET", "/ok"))
                  reset && sibling.status == 200 && sibling.bodyText == "ok"
                }
              } finally client.close()
            }
            assertTrue(results.forall(identity))
          }
        }
      },
      test(
        "gzip bomb over maxDecompressedSize maps to 413/close on H1 and FLOW_CONTROL_ERROR reset on H2 with bounded handler bytes",
      ) {
        val maxDecompressed = 1024L
        val totalInflated   = 200000
        val bytesSeen       = new AtomicLong(0L)
        val routes          = Routes(
          Route(
            RoutePattern(Method.POST, "/count"),
            handler { (req: Request) =>
              var count = 0L
              req.body.toStream.runForeach { _ =>
                count += 1L
                bytesSeen.set(count)
              } match {
                case Right(_)         => responseAsResult(Response.text(count.toString))
                case Left(impossible) => throw impossible
              }
            },
          ),
          Route(
            RoutePattern(Method.GET, "/ok"),
            handler { (_: Request) => responseAsResult(Response.text("ok")) },
          ),
        )
        val bomb            = gzip(Array.fill[Byte](totalInflated)('a'.toByte))
        withServer(setup, config = RequestDecompression.Strict(maxDecompressed), routes = routes) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val outcome = compressedRequest(client, "gzip", bomb, path = "/count")
              if (setup.isH1) {
                val response = responseOf(outcome)
                val closed   = client.readByte() == -1
                assertTrue(
                  response.status == 413,
                  closed,
                  bytesSeen.get() <= maxDecompressed,
                  bytesSeen.get() < totalInflated.toLong,
                )
              } else {
                val reset   = outcome match {
                  case ClientOutcome.Reset(code) => code == H2Error.Code.FLOW_CONTROL_ERROR
                  case other                     => false
                }
                val sibling = responseOf(client.request("GET", "/ok"))
                assertTrue(
                  reset,
                  sibling.status == 200,
                  sibling.bodyText == "ok",
                  bytesSeen.get() <= maxDecompressed,
                  bytesSeen.get() < totalInflated.toLong,
                )
              }
            } finally client.close()
          }
        }
      },
      test(
        "Connector.maxRequestBodySize caps decompressed bytes under default Strict policy",
      ) {
        val connectorCap  = 1024L
        val totalInflated = 200000
        val bytesSeen     = new AtomicLong(0L)
        val routes        = Routes(
          Route(
            RoutePattern(Method.POST, "/count"),
            handler { (req: Request) =>
              var count = 0L
              req.body.toStream.runForeach { _ =>
                count += 1L
                bytesSeen.set(count)
              } match {
                case Right(_)         => responseAsResult(Response.text(count.toString))
                case Left(impossible) => throw impossible
              }
            },
          ),
          Route(
            RoutePattern(Method.GET, "/ok"),
            handler { (_: Request) => responseAsResult(Response.text("ok")) },
          ),
        )
        val bomb          = gzip(Array.fill[Byte](totalInflated)('e'.toByte))
        withServer(
          setup,
          config = RequestDecompression.Strict(),
          routes = routes,
          maxRequestBodySize = connectorCap,
        ) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val outcome = compressedRequest(client, "gzip", bomb, path = "/count")
              if (setup.isH1) {
                val response = responseOf(outcome)
                val closed   = client.readByte() == -1
                assertTrue(
                  response.status == 413,
                  closed,
                  bytesSeen.get() <= connectorCap,
                  bytesSeen.get() < totalInflated.toLong,
                )
              } else {
                val reset   = outcome match {
                  case ClientOutcome.Reset(code) => code == H2Error.Code.FLOW_CONTROL_ERROR
                  case other                     => false
                }
                val sibling = responseOf(client.request("GET", "/ok"))
                assertTrue(
                  reset,
                  sibling.status == 200,
                  sibling.bodyText == "ok",
                  bytesSeen.get() <= connectorCap,
                  bytesSeen.get() < totalInflated.toLong,
                )
              }
            } finally client.close()
          }
        }
      },
      test(
        "Route.bodyLimit caps decompressed bytes even when the connector limit is larger",
      ) {
        val routeCap      = 512L
        val totalInflated = 100000
        val bytesSeen     = new AtomicLong(0L)
        val routes        = Routes(
          Route(
            RoutePattern(Method.POST, "/limited"),
            handler { (req: Request) =>
              var count = 0L
              req.body.toStream.runForeach { _ =>
                count += 1L
                bytesSeen.set(count)
              } match {
                case Right(_)         => responseAsResult(Response.text(count.toString))
                case Left(impossible) => throw impossible
              }
            },
          ).bodyLimit(routeCap),
          Route(
            RoutePattern(Method.GET, "/ok"),
            handler { (_: Request) => responseAsResult(Response.text("ok")) },
          ),
        )
        val bomb          = gzip(Array.fill[Byte](totalInflated)('f'.toByte))
        withServer(
          setup,
          config = RequestDecompression.Strict(),
          routes = routes,
        ) { port =>
          ZIO.attemptBlocking {
            val client = setup.newClient(port)
            try {
              val outcome = compressedRequest(client, "gzip", bomb, path = "/limited")
              if (setup.isH1) {
                val response = responseOf(outcome)
                val closed   = client.readByte() == -1
                assertTrue(
                  response.status == 413,
                  closed,
                  bytesSeen.get() <= routeCap,
                  bytesSeen.get() < totalInflated.toLong,
                )
              } else {
                val reset   = outcome match {
                  case ClientOutcome.Reset(code) => code == H2Error.Code.FLOW_CONTROL_ERROR
                  case other                     => false
                }
                val sibling = responseOf(client.request("GET", "/ok"))
                assertTrue(
                  reset,
                  sibling.status == 200,
                  sibling.bodyText == "ok",
                  bytesSeen.get() <= routeCap,
                  bytesSeen.get() < totalInflated.toLong,
                )
              }
            } finally client.close()
          }
        }
      },
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("ServerDecompressionIntegrationSpec")(
      protocolSuite(H1Setup),
      protocolSuite(H2Setup),
      test("shared cleartext H1H2C connector decodes requests on both H1 and H2 connections") {
        val compressed = gzip(PayloadBytes)
        withSharedCleartextServer(RequestDecompression.Strict()) { port =>
          ZIO.attemptBlocking {
            val h1Client = new RawH1CompressionClient(port)
            val h2Client = new RawH2CompressionClient(port)
            try {
              val h1 = responseOf(compressedRequest(h1Client, "gzip", compressed))
              val h2 = responseOf(compressedRequest(h2Client, "gzip", compressed))
              assertTrue(
                h1.status == 200,
                h1.body == Chunk.fromArray(PayloadBytes),
                h2.status == 200,
                h2.body == Chunk.fromArray(PayloadBytes),
              )
            } finally {
              h1Client.close()
              h2Client.close()
            }
          }
        }
      },
      test("per-connector decompression is isolated on one LoomServer (H1C strict, H2C disabled)") {
        val compressed = gzip(PayloadBytes)
        withTwoConnectors(
          Connector(
            bind = BindAddress.localhost(0),
            protocol = Protocol.H1C(),
            requestDecompression = RequestDecompression.Strict(),
          ),
          Connector(
            bind = BindAddress.localhost(0),
            protocol = Protocol.H2C(),
            requestDecompression = RequestDecompression.Disabled,
          ),
        ) { (h1Port, h2Port) =>
          ZIO.attemptBlocking {
            val h1Client = new RawH1CompressionClient(h1Port)
            val h2Client = new RawH2CompressionClient(h2Port)
            try {
              val h1 = responseOf(compressedRequest(h1Client, "gzip", compressed))
              val h2 = responseOf(compressedRequest(h2Client, "gzip", compressed))
              assertTrue(
                h1.status == 200,
                h1.body == Chunk.fromArray(PayloadBytes),
                h2.status == 200,
                h2.body == Chunk.fromArray(compressed),
                h2.body != Chunk.fromArray(PayloadBytes),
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
