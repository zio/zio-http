package zio.http

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

/**
 * Client-side response decompression across all three JVM client legs
 * ([[PooledLoomH2Client]], [[LoomH2ClientDriver]], [[JavaH2Client]]).
 *
 * Server routes return precompressed gzip/deflate bytes with explicit
 * `Content-Encoding` headers, so no server compression feature is required.
 */
object ClientDecompressionSpec extends ZIOSpecDefault {

  private val BigText: String                   = "The quick brown fox jumps over the lazy dog. " * 200
  private val BigBytes: Array[Byte]             = BigText.getBytes(StandardCharsets.UTF_8)
  private val UnknownText: String               = "raw-br-payload"
  private val StreamBytes: Array[Byte]          = {
    val bytes = new Array[Byte](256 * 1024)
    var i     = 0
    while (i < bytes.length) {
      bytes(i) = (((i * 31) ^ (i / 7)) & 0xff).toByte
      i += 1
    }
    bytes
  }
  private val BombBytes: Array[Byte]            = Array.fill[Byte](4 * 1024 * 1024)(0x41.toByte)
  private val SmallBombBytes: Array[Byte]       = Array.fill[Byte](64 * 1024)(0x41.toByte)
  private val WireBytes: Array[Byte]            = {
    val bytes = new Array[Byte](64 * 1024)
    val rnd   = new java.util.Random(42L)
    rnd.nextBytes(bytes)
    bytes
  }
  private val PrecompressedGzip: Array[Byte]    = gzip(BigBytes)
  private val PrecompressedDeflate: Array[Byte] = deflate(BigBytes)
  private val StreamGzip: Array[Byte]           = gzip(StreamBytes)
  private val BombGzip: Array[Byte]             = gzip(BombBytes)
  private val SmallBombGzip: Array[Byte]        = gzip(SmallBombBytes)
  private val CorruptGzip: Array[Byte]          = {
    val bytes = gzip(BigBytes)
    bytes(bytes.length - 6) = (bytes(bytes.length - 6) ^ 0xff).toByte
    bytes
  }
  private val TruncatedGzip: Array[Byte]        = gzip(BigBytes).dropRight(5)
  private val SmallCorruptGzip: Array[Byte]     = {
    val bytes = gzip("small-corrupt".getBytes(StandardCharsets.UTF_8))
    bytes(bytes.length - 6) = (bytes(bytes.length - 6) ^ 0xff).toByte
    bytes
  }
  private val TruncatedDeflate: Array[Byte]     = deflate(BigBytes).dropRight(4)

  private def gzip(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val gz  = new GZIPOutputStream(out)
    try {
      gz.write(bytes)
      gz.finish()
    } finally gz.close()
    out.toByteArray
  }

  private def deflate(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val df  = new DeflaterOutputStream(out)
    try {
      df.write(bytes)
      df.finish()
    } finally df.close()
    out.toByteArray
  }

  private def route(method: Method, path: String)(f: Request => Response): Route[Any] =
    Route(RoutePattern(method, path), handler { (request: Request) => responseAsResult(f(request)) })

  private def precompressed(
    encoding: String,
    bytes: Array[Byte],
    contentType: ContentType = ContentType.`text/plain`,
  ): Response =
    Response(
      Status.Ok,
      Headers(
        "content-type"     -> contentType.render,
        "content-encoding" -> encoding,
        "content-length"   -> bytes.length.toString,
      ),
      Body.fromArray(bytes, contentType),
    )

  private val RoutesUnderTest: Routes[Any] = Routes(
    route(Method.GET, "/big")(_ => precompressed("gzip", PrecompressedGzip)),
    route(Method.HEAD, "/big")(_ =>
      Response(
        Status.Ok,
        Headers(
          "content-type"     -> "text/plain",
          "content-encoding" -> "gzip",
          "content-length"   -> PrecompressedGzip.length.toString,
        ),
        Body.empty,
      ),
    ),
    route(Method.GET, "/big-deflate")(_ => precompressed("deflate", PrecompressedDeflate)),
    route(Method.GET, "/negotiated")(request => {
      val accept = request.headers.rawGet("accept-encoding").toOption.getOrElse("")
      if (accept.trim == "deflate") precompressed("deflate", PrecompressedDeflate)
      else precompressed("gzip", PrecompressedGzip)
    }),
    route(Method.GET, "/echo-ae")(request =>
      Response.text(Status.Ok, request.headers.rawGet("accept-encoding").toOption.getOrElse("absent")),
    ),
    route(Method.GET, "/ok")(_ => Response.text(Status.Ok, "pool-ok")),
    route(Method.GET, "/precompressed")(_ => precompressed("X-GZIP", PrecompressedGzip)),
    route(Method.GET, "/identity-encoding")(_ =>
      Response(
        Status.Ok,
        Headers("content-type" -> "text/plain", "content-encoding" -> "identity"),
        Body.fromString("identity-body"),
      ),
    ),
    route(Method.GET, "/unknown-encoding")(_ => precompressed("br", UnknownText.getBytes(StandardCharsets.UTF_8))),
    route(Method.GET, "/corrupt-gzip")(_ => precompressed("gzip", CorruptGzip)),
    route(Method.GET, "/corrupt-small-gzip")(_ => precompressed("gzip", SmallCorruptGzip)),
    route(Method.GET, "/truncated-gzip")(_ => precompressed("gzip", TruncatedGzip)),
    route(Method.GET, "/truncated-deflate")(_ => precompressed("deflate", TruncatedDeflate)),
    route(Method.GET, "/bomb")(_ => precompressed("gzip", BombGzip)),
    route(Method.GET, "/small-bomb")(_ => precompressed("gzip", SmallBombGzip)),
    route(Method.GET, "/wire-big")(_ =>
      Response(Status.Ok, Headers("content-type" -> "application/octet-stream"), Body.fromArray(WireBytes)),
    ),
    route(Method.GET, "/stream")(_ => precompressed("gzip", StreamGzip)),
    route(Method.GET, "/redirect")(_ =>
      Response(Status.Found, Headers("location" -> "/big"), Body.fromString(BigText)),
    ),
    route(Method.GET, "/redirect-encoded")(_ =>
      Response(Status.Found, Headers("location" -> "/big"), Body.fromArray(PrecompressedGzip)),
    ),
    route(Method.GET, "/no-content")(_ => Response(Status.NoContent)),
    route(Method.GET, "/no-content-encoded")(_ =>
      Response(Status.NoContent, Headers("content-encoding" -> "gzip"), Body.empty),
    ),
    route(Method.GET, "/not-modified")(_ =>
      Response(Status.NotModified, Headers("content-encoding" -> "gzip"), Body.empty),
    ),
  )

  private sealed trait Leg {
    def name: String
    def port(ports: Ports): Int
  }

  private final case class Ports(h2: Int, h1: Int)

  private object LoomLeg extends Leg {
    val name: String            = "LoomH2ClientDriver"
    def port(ports: Ports): Int = ports.h2
  }

  private object PooledLeg extends Leg {
    val name: String            = "PooledLoomH2Client"
    def port(ports: Ports): Int = ports.h2
  }

  private object JavaLeg extends Leg {
    val name: String            = "JavaH2Client"
    def port(ports: Ports): Int = ports.h1
  }

  private val Legs: List[Leg] = List(LoomLeg, PooledLeg, JavaLeg)

  private def withPooled[R](config: ClientConfig)(use: PooledLoomH2Client => R): R = {
    val pool = PooledLoomH2Client(config)
    try use(pool)
    finally pool.close()
  }

  private def absUrl(raw: String): URL =
    URL.parse(raw).fold(err => throw new IllegalArgumentException("Invalid test URL: " + err), identity)

  private def requestFor(
    port: Int,
    path: String,
    method: Method = Method.GET,
    headers: List[(String, String)] = Nil,
  ): Request =
    headers.foldLeft(Request.get(absUrl(s"http://127.0.0.1:$port$path")).method(method)) {
      case (request, (name, value)) =>
        request.addHeader(name, value)
    }

  private def sendAndRead(
    leg: Leg,
    ports: Ports,
    config: ClientConfig,
    path: String,
    method: Method = Method.GET,
    headers: List[(String, String)] = Nil,
  ): (Response, Array[Byte]) = {
    val port     = leg.port(ports)
    val request  = requestFor(port, path, method, headers)
    val response =
      if (leg eq PooledLeg) withPooled(config)(_.send(request))
      else if (leg eq LoomLeg) LoomH2ClientDriver(config).send(request)
      else JavaH2Client(config).send(request)
    (response, response.body.toArray)
  }

  private def causes(error: Throwable): List[Throwable] = {
    val builder = List.newBuilder[Throwable]
    var cur     = error
    while (cur != null) {
      builder += cur
      cur = cur.getCause
    }
    builder.result()
  }

  private def failureOf(
    leg: Leg,
    ports: Ports,
    config: ClientConfig,
    path: String,
    method: Method = Method.GET,
    headers: List[(String, String)] = Nil,
  ): Throwable = {
    val outcome =
      try {
        sendAndRead(leg, ports, config, path, method, headers)
        None
      } catch {
        case failure: Throwable => Some(failure)
      }
    outcome.getOrElse(throw new AssertionError(s"${leg.name}: expected failure for $path"))
  }

  private def first[A](error: Throwable)(implicit tag: scala.reflect.ClassTag[A]): Option[A] =
    causes(error).collectFirst { case value if tag.runtimeClass.isInstance(value) => value.asInstanceOf[A] }

  private def withServers(use: Ports => TestResult): TestResult = {
    val h2Handle =
      LoomServer(
        Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2C()),
      ).serve(RoutesUnderTest, Context.empty)
    val h1Handle =
      LoomServer(
        Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C()),
      ).serve(RoutesUnderTest, Context.empty)
    try use(Ports(portOf(h2Handle), portOf(h1Handle)))
    finally {
      h1Handle.shutdownAndWait()
      h2Handle.shutdownAndWait()
    }
  }

  private def portOf(handle: ServerHandle): Int =
    handle.bindings.head.address match {
      case BoundAddress.Tcp(_, port) => port
      case other                     => throw new AssertionError("Expected TCP binding but found: " + other)
    }

  private def enabled(
    maxDecompressedSize: Long = ResponseDecompression.DefaultMaxDecompressedSize,
  ): ClientConfig =
    ClientConfig(responseDecompression = ResponseDecompression.Strict(maxDecompressedSize))

  private def asText(bytes: Array[Byte]): String = new String(bytes, StandardCharsets.UTF_8)

  def spec = suite("ClientDecompressionSpec")(
    test("Accept-Encoding is added by default and gzip/deflate responses decode on every leg") {
      withServers { ports =>
        val results = Legs.map { leg =>
          val (autoResp, autoBytes)                           = sendAndRead(leg, ports, enabled(), "/big")
          val (deflateResp, deflateBytes)                     = sendAndRead(leg, ports, enabled(), "/big-deflate")
          val (negotiatedAutoResp, negotiatedAutoBytes)       =
            sendAndRead(leg, ports, enabled(), "/negotiated")
          val (negotiatedDeflateResp, negotiatedDeflateBytes) =
            sendAndRead(leg, ports, enabled(), "/negotiated", headers = List("accept-encoding" -> "deflate"))
          val (echoResp, echoBytes)                           = sendAndRead(leg, ports, enabled(), "/echo-ae")
          val (deflateEchoResp, deflateEchoBytes)             =
            sendAndRead(leg, ports, enabled(), "/echo-ae", headers = List("accept-encoding" -> "deflate"))
          val (brEchoResp, brEchoBytes)                       =
            sendAndRead(leg, ports, enabled(), "/echo-ae", headers = List("accept-encoding" -> "br"))
          (
            leg.name,
            autoResp.status == Status.Ok &&
              !autoResp.headers.has("content-encoding") &&
              autoResp.headers.rawGet("content-type").exists(_.contains("text/plain")) &&
              asText(autoBytes) == BigText &&
              deflateResp.status == Status.Ok &&
              !deflateResp.headers.has("content-encoding") &&
              asText(deflateBytes) == BigText &&
              negotiatedAutoResp.status == Status.Ok &&
              !negotiatedAutoResp.headers.has("content-encoding") &&
              asText(negotiatedAutoBytes) == BigText &&
              negotiatedDeflateResp.status == Status.Ok &&
              !negotiatedDeflateResp.headers.has("content-encoding") &&
              asText(negotiatedDeflateBytes) == BigText &&
              echoResp.status == Status.Ok &&
              asText(echoBytes) == "gzip, deflate" &&
              deflateEchoResp.status == Status.Ok &&
              asText(deflateEchoBytes) == "deflate" &&
              brEchoResp.status == Status.Ok &&
              asText(brEchoBytes) == "br",
          )
        }
        assertTrue(results.forall(_._2))
      }
    },
    test("decompression strips Content-Encoding and stale Content-Length while preserving Content-Type") {
      withServers { ports =>
        val results = Legs.map { leg =>
          val (response, bytes) = sendAndRead(leg, ports, enabled(), "/precompressed")
          (
            leg.name,
            response.status == Status.Ok &&
              !response.headers.has("content-encoding") &&
              !response.headers.has("content-length") &&
              response.headers.rawGet("content-type").exists(_.contains("text/plain")) &&
              response.body.contentType == ContentType.`text/plain` &&
              asText(bytes) == BigText,
          )
        }
        assertTrue(results.forall(_._2))
      }
    },
    test("Disabled default sends no Accept-Encoding and leaves responses untouched") {
      withServers { ports =>
        val results = Legs.map { leg =>
          val (echoResp, echoBytes) = sendAndRead(leg, ports, ClientConfig(), "/echo-ae")
          val (preResp, preBytes)   = sendAndRead(leg, ports, ClientConfig(), "/precompressed")
          (
            leg.name,
            echoResp.status == Status.Ok &&
              !echoResp.headers.has("content-encoding") &&
              asText(echoBytes) == "absent" &&
              preResp.status == Status.Ok &&
              preResp.headers.rawGet("content-encoding").contains("X-GZIP") &&
              java.util.Arrays.equals(preBytes, PrecompressedGzip) &&
              preResp.headers.has("content-length"),
          )
        }
        assertTrue(results.forall(_._2))
      }
    },
    test("identity Content-Encoding is untouched and NonStrict decodes supported codings") {
      withServers { ports =>
        val nonStrict = ClientConfig(responseDecompression = ResponseDecompression.NonStrict())
        val results   = Legs.map { leg =>
          val (identityResp, identityBytes) = sendAndRead(leg, ports, nonStrict, "/identity-encoding")
          val (bigResp, bigBytes)           = sendAndRead(leg, ports, nonStrict, "/big")
          (
            leg.name,
            identityResp.status == Status.Ok &&
              identityResp.headers.rawGet("content-encoding").contains("identity") &&
              asText(identityBytes) == "identity-body" &&
              bigResp.status == Status.Ok &&
              !bigResp.headers.has("content-encoding") &&
              asText(bigBytes) == BigText,
          )
        }
        assertTrue(results.forall(_._2))
      }
    },
    test("unknown Content-Encoding fails Strict with IOException naming it and passes through NonStrict") {
      withServers { ports =>
        val strictResults = Legs.map { leg =>
          val failure = failureOf(leg, ports, enabled(), "/unknown-encoding")
          val io      = first[IOException](failure)
          (leg.name, io.exists(value => value.getMessage != null && value.getMessage.contains("br")))
        }
        val nonStrict     = ClientConfig(responseDecompression = ResponseDecompression.NonStrict())
        val passResults   = Legs.map { leg =>
          val (response, bytes) = sendAndRead(leg, ports, nonStrict, "/unknown-encoding")
          (
            leg.name,
            response.status == Status.Ok &&
              response.headers.rawGet("content-encoding").contains("br") &&
              asText(bytes) == UnknownText,
          )
        }
        assertTrue(strictResults.forall(_._2), passResults.forall(_._2))
      }
    },
    test("corrupt and truncated compressed responses fail with IOException on every leg") {
      withServers { ports =>
        val results = Legs.flatMap { leg =>
          List(
            leg.name + "/corrupt-gzip"      -> failureOf(leg, ports, enabled(), "/corrupt-gzip"),
            leg.name + "/truncated-gzip"    -> failureOf(leg, ports, enabled(), "/truncated-gzip"),
            leg.name + "/truncated-deflate" -> failureOf(leg, ports, enabled(), "/truncated-deflate"),
          ).map { case (label, failure) =>
            (label, first[IOException](failure).isDefined)
          }
        }
        assertTrue(results.forall(_._2))
      }
    },
    test("zip bomb trips maxDecompressedSize with ResponseBodyTooLarge and respects the min effective cap") {
      withServers { ports =>
        val bombCap     = 4096L
        val bombConfig  = ClientConfig(
          responseDecompression = ResponseDecompression.Strict(maxDecompressedSize = bombCap),
        )
        val bombResults = Legs.map { leg =>
          val failure = failureOf(leg, ports, bombConfig, "/bomb")
          val cap     = first[ResponseBodyTooLarge](failure)
          (leg.name, cap.exists(_.maxBytes == bombCap))
        }

        val effectiveConfig  = ClientConfig(
          maxResponseBodySize = 3072L,
          responseDecompression = ResponseDecompression.Strict(maxDecompressedSize = 1024L * 1024L),
        )
        val effectiveResults = Legs.map { leg =>
          val failure = failureOf(leg, ports, effectiveConfig, "/small-bomb")
          val cap     = first[ResponseBodyTooLarge](failure)
          (leg.name, cap.exists(_.maxBytes == 3072L))
        }

        val wireCap     = 2048L
        val wireConfig  = ClientConfig(
          maxResponseBodySize = wireCap,
          responseDecompression = ResponseDecompression.Strict(maxDecompressedSize = 4096L),
        )
        val wireResults = Legs.map { leg =>
          val failure = failureOf(leg, ports, wireConfig, "/wire-big")
          val cap     = first[ResponseBodyTooLarge](failure)
          (leg.name, cap.exists(_.maxBytes == wireCap))
        }
        assertTrue(
          bombResults.forall(_._2),
          effectiveResults.forall(_._2),
          wireResults.forall(_._2),
        )
      }
    },
    test("pooled leg reuses one connection across sequential compressed responses") {
      withServers { ports =>
        val config = ClientConfig(responseDecompression = ResponseDecompression.Strict())
        val url    = absUrl(s"http://127.0.0.1:${ports.h2}/big")
        withPooled(config) { pool =>
          val first      = pool.send(Request.get(url))
          val firstBody  = asText(first.body.toArray)
          val stats1     = pool.stats
          val second     = pool.send(Request.get(url))
          val secondBody = asText(second.body.toArray)
          val stats2     = pool.stats
          assertTrue(
            firstBody == BigText,
            secondBody == BigText,
            stats1.checkedOut == 0,
            stats1.idle == 1,
            stats2.checkedOut == 0,
          )
        }
      }
    },
    test("redirect to a compressed target returns only the final decompressed response") {
      withServers { ports =>
        val results = Legs.flatMap { leg =>
          List("/redirect", "/redirect-encoded").map { path =>
            val (response, bytes) = sendAndRead(leg, ports, enabled(), path)
            (
              leg.name + path,
              response.status == Status.Ok &&
                !response.headers.has("content-encoding") &&
                asText(bytes) == BigText,
            )
          }
        }
        assertTrue(results.forall(_._2))
      }
    },
    test("HEAD, 204 and 304 responses remain bodyless and undecoded") {
      withServers { ports =>
        val results = Legs.flatMap { leg =>
          val (headResp, headBytes)                 = sendAndRead(leg, ports, enabled(), "/big", Method.HEAD)
          val (noContentResp, noContentBytes)       = sendAndRead(leg, ports, enabled(), "/no-content")
          val (noContentEncResp, noContentEncBytes) =
            sendAndRead(leg, ports, enabled(), "/no-content-encoded")
          val (notModifiedResp, notModifiedBytes)   = sendAndRead(leg, ports, enabled(), "/not-modified")
          List(
            (
              leg.name + "/head",
              headResp.status == Status.Ok &&
                headBytes.isEmpty &&
                headResp.headers.rawGet("content-encoding").contains("gzip"),
            ),
            (
              leg.name + "/204",
              noContentResp.status == Status.NoContent &&
                noContentBytes.isEmpty &&
                !noContentResp.headers.has("content-encoding"),
            ),
            (
              leg.name + "/204-encoded",
              noContentEncResp.status == Status.NoContent &&
                noContentEncBytes.isEmpty &&
                noContentEncResp.headers.rawGet("content-encoding").contains("gzip"),
            ),
            (
              leg.name + "/304",
              notModifiedResp.status == Status.NotModified &&
                notModifiedBytes.isEmpty &&
                notModifiedResp.headers.rawGet("content-encoding").contains("gzip"),
            ),
          )
        }
        assertTrue(results.forall(_._2))
      }
    },
    test("pooled slot is released when a decompressed stream errors") {
      withServers { ports =>
        val config     = ClientConfig(
          pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
          responseDecompression = ResponseDecompression.Strict(maxDecompressedSize = 4096L),
        )
        val bombUrl    = absUrl(s"http://127.0.0.1:${ports.h2}/bomb")
        val corruptUrl = absUrl(s"http://127.0.0.1:${ports.h2}/corrupt-small-gzip")
        val okUrl      = absUrl(s"http://127.0.0.1:${ports.h2}/ok")
        withPooled(config) { pool =>
          val bombFailure   =
            try {
              val response = pool.send(Request.get(bombUrl))
              response.body.toArray
              None
            } catch { case failure: Throwable => Some(failure) }
          val afterBomb     = pool.stats
          val nextAfterBomb = pool.send(Request.get(okUrl))
          val nextBombText  = asText(nextAfterBomb.body.toArray)

          val corruptFailure   =
            try {
              val response = pool.send(Request.get(corruptUrl))
              response.body.toArray
              None
            } catch { case failure: Throwable => Some(failure) }
          val afterCorrupt     = pool.stats
          val nextAfterCorrupt = pool.send(Request.get(okUrl))
          val nextCorruptText  = asText(nextAfterCorrupt.body.toArray)

          assertTrue(
            bombFailure.exists(failure => first[ResponseBodyTooLarge](failure).exists(_.maxBytes == 4096L)),
            afterBomb.checkedOut == 0,
            nextAfterBomb.status == Status.Ok,
            nextBombText == "pool-ok",
            corruptFailure.exists(failure => first[IOException](failure).isDefined),
            afterCorrupt.checkedOut == 0,
            nextAfterCorrupt.status == Status.Ok,
            nextCorruptText == "pool-ok",
          )
        }
      }
    },
    test("pooled decompression streams lazily, releases the slot on partial consumption and cancel") {
      withServers { ports =>
        val config = ClientConfig(
          pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
          responseDecompression = ResponseDecompression.Strict(maxDecompressedSize = 4L * 1024L * 1024L),
        )
        val url    = absUrl(s"http://127.0.0.1:${ports.h2}/stream")
        val okUrl  = absUrl(s"http://127.0.0.1:${ports.h2}/ok")
        withPooled(config) { pool =>
          val response     = pool.send(Request.get(url))
          val lazyBody     = response.body.toStream.knownChunk.isEmpty
          val prefix       = response.body.toStream.take(1024L).runFold(0L)((n: Long, _: Byte) => n + 1L) match {
            case Right(n) => n
            case Left(_)  => -1L
          }
          val afterPartial = pool.stats
          val next         = pool.send(Request.get(okUrl))
          val nextText     = asText(next.body.toArray)
          val full         = pool.send(Request.get(url))
          val fullBytes    = full.body.toArray
          val fullOk       = java.util.Arrays.equals(fullBytes, StreamBytes)
          val afterFull    = pool.stats

          val exchange      = pool.sendCancellable(Request.get(url))
          val cancelledResp = exchange.await()
          val cancelLazy    = cancelledResp.body.toStream.knownChunk.isEmpty
          exchange.cancel()
          val afterCancel   = pool.stats
          val retry         = pool.send(Request.get(okUrl))
          val retryText     = asText(retry.body.toArray)

          assertTrue(
            response.status == Status.Ok,
            !response.headers.has("content-encoding"),
            lazyBody,
            prefix == 1024L,
            afterPartial.checkedOut == 0,
            next.status == Status.Ok,
            nextText == "pool-ok",
            full.status == Status.Ok,
            fullOk,
            afterFull.checkedOut == 0,
            cancelLazy,
            afterCancel.checkedOut == 0,
            retry.status == Status.Ok,
            retryText == "pool-ok",
          )
        }
      }
    },
  ) @@ sequential
}
