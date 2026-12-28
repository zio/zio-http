/*
 * Copyright 2026 the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package zio.http

import java.io.IOException
import java.nio.charset.StandardCharsets

import zio.blocks.async.block
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.streams.Stream
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

object CompressionIntegrationSpec extends ZIOSpecDefault {

  private val BigText: String       = "The quick brown fox jumps over the lazy dog. " * 200
  private val BigBytes: Array[Byte] = BigText.getBytes(StandardCharsets.UTF_8)

  private val textRoutes: Routes[Any] =
    Routes(
      Route(
        RoutePattern.GET,
        handler { (_: Request) =>
          responseAsResult(Response(Status.Ok, Headers("content-type" -> "text/plain"), Body.fromString(BigText)))
        },
      ),
      Route(
        RoutePattern.POST,
        handler { (req: Request) =>
          val bytes = req.body.toArray
          responseAsResult(
            Response(
              Status.Ok,
              Headers("content-type" -> "application/octet-stream"),
              Body.fromArray(bytes),
            ),
          )
        },
      ),
    )

  private def withServer(connector: Connector, routes: Routes[Any])(use: Int => TestResult): TestResult = {
    val handle = LoomServer(connector).serve(routes, Context.empty)
    try {
      val port = handle.bindings.head.address match {
        case BoundAddress.Tcp(_, value) => value
        case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
      }
      use(port)
    } finally handle.shutdownAndWait()
  }

  private def url(port: Int, path: String): URL =
    URL.parse(s"http://127.0.0.1:$port$path") match {
      case Right(u) => u
      case Left(e)  => throw new AssertionError("bad test URL: " + e)
    }

  private def encodeBytes(algorithm: CompressionAlgorithm, bytes: Array[Byte]): Array[Byte] =
    Compression.encodeStream(algorithm, Stream.fromChunk(Chunk.fromArray(bytes))).runCollectAsync.block match {
      case Right(chunk) => chunk.toArray
      case Left(error)  => throw error
    }

  private def decodeBytes(codings: Vector[Coding], bytes: Array[Byte]): Array[Byte] =
    Compression.decodeBytes(
      codings,
      DecompressionConfig.default,
      1L << 24,
      bytes,
      limit => new RuntimeException("too large: " + limit),
      detail => new RuntimeException(detail),
    )

  private def rawBodyViaH11(port: Int, acceptEncoding: String, path: String = "/"): Response = {
    val client = JavaH2Client.h11(ClientConfig(responseDecompression = DecompressionConfig.disabled))
    try {
      val req = Request.get(url(port, path)).addHeader("accept-encoding", acceptEncoding)
      client.send(req)
    } finally {
      // JavaH2Client is stateless; nothing to close.
    }
  }

  private def availableResponseCodings: Vector[Coding] =
    Vector(Coding.Gzip, Coding.Deflate, Coding.Brotli, Coding.Zstd).filter(Compression.codingAvailable)

  def spec = suite("CompressionIntegrationSpec")(
    test("H1 negotiation picks each available coding and returns decodable bodies") {
      val connector = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H1C(),
        responseCompression = ResponseCompressionConfig.default,
      )
      withServer(connector, textRoutes) { port =>
        val codings = availableResponseCodings
        val results = codings.map { coding =>
          val resp    = rawBodyViaH11(port, coding.token)
          val header  = resp.headers.rawGet("content-encoding").toOption
          val decoded = header match {
            case Some(value) if value == coding.token =>
              val body = resp.body.toArray
              Compression.decodeBytes(
                Vector(coding),
                DecompressionConfig.default,
                1L << 24,
                body,
                _ => new RuntimeException("too large"),
                d => new RuntimeException(d),
              )
            case Some(other) => throw new AssertionError(s"expected ${coding.token} got $other")
            case None => throw new AssertionError(s"missing content-encoding for ${coding.token}")
          }
          val vary    = resp.headers.rawGet("vary").toOption.exists(_.toLowerCase.contains("accept-encoding"))
          decoded.sameElements(BigBytes) && vary && !resp.headers.has("content-length")
        }
        assertTrue(
          codings.nonEmpty,
          codings.contains(Coding.Gzip),
          codings.contains(Coding.Deflate),
          results.forall(identity),
        )
      }
    },
    test("H1 request decompression handles gzip, deflate, and stacked bodies, rejects unknown strictly") {
      val connector = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H1C(),
        requestDecompression = DecompressionConfig.serverDefault,
        maxRequestBodySize = 4L * 1024L * 1024L,
      )
      withServer(connector, textRoutes) { port =>
        val client      = JavaH2Client.h11(ClientConfig(responseDecompression = DecompressionConfig.disabled))
        val codings     =
          Vector(Coding.Gzip, Coding.Deflate, Coding.Brotli, Coding.Zstd).filter(Compression.codingAvailable)
        val encoded     = codings.foldLeft(BigBytes) { (current, coding) =>
          val algo = coding match {
            case Coding.Gzip    => CompressionAlgorithm.Gzip()
            case Coding.Deflate => CompressionAlgorithm.Deflate()
            case Coding.Brotli  => CompressionAlgorithm.Brotli()
            case Coding.Zstd    => CompressionAlgorithm.Zstd()
          }
          encodeBytes(algo, current)
        }
        val req         = Request
          .post(url(port, "/"), Body.fromArray(encoded))
          .addHeader("content-encoding", codings.map(_.token).mkString(", "))
        val resp        = client.send(req)
        val unknownReq  = Request
          .post(url(port, "/"), Body.fromArray(Array[Byte](1, 2, 3)))
          .addHeader("content-encoding", "compress")
        val unknownResp = client.send(unknownReq)
        assertTrue(
          resp.status == Status.Ok,
          resp.body.toArray.sameElements(BigBytes),
          unknownResp.status == Status.UnsupportedMediaType,
        )
      }
    },
    test("H2C request decompression handles compressed request bodies") {
      val compressed          = encodeBytes(CompressionAlgorithm.Gzip(), BigBytes)
      val routes: Routes[Any] = Routes(
        Route(
          RoutePattern(Method.POST, "/echo"),
          handler { (req: Request) =>
            responseAsResult(
              Response(
                Status.Ok,
                Headers("content-type" -> "application/octet-stream"),
                Body.fromArray(req.body.toArray),
              ),
            )
          },
        ),
      )
      val connector           = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H2C(),
        requestDecompression = DecompressionConfig.serverDefault,
        maxRequestBodySize = 4L * 1024L * 1024L,
      )
      withServer(connector, routes) { port =>
        val client = LoomH2ClientDriver(ClientConfig(responseDecompression = DecompressionConfig.disabled))
        val req    = Request
          .post(url(port, "/echo"), Body.fromArray(compressed))
          .addHeader("content-encoding", "gzip")
        val resp   = client.send(req)
        assertTrue(
          resp.status == Status.Ok,
          resp.body.toArray.sameElements(BigBytes),
        )
      }
    },
    test("H2C response compression works through the raw wire") {
      val connector = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H2C(),
        responseCompression = ResponseCompressionConfig.default,
      )
      withServer(connector, textRoutes) { port =>
        val client  = LoomH2ClientDriver(ClientConfig(responseDecompression = DecompressionConfig.disabled))
        val resp    = client.send(Request.get(url(port, "/")).addHeader("accept-encoding", "gzip, deflate"))
        val coding  = resp.headers.rawGet("content-encoding").toOption.flatMap(Coding.fromToken)
        val body    = resp.body.toArray
        val decoded = coding.map(c => decodeBytes(Vector(c), body))
        assertTrue(
          resp.status == Status.Ok,
          coding.isDefined,
          decoded.exists(_.sameElements(BigBytes)),
          resp.headers.rawGet("vary").toOption.exists(_.toLowerCase.contains("accept-encoding")),
        )
      }
    },
    test("client trusts decode stacked responses; all H2 legs advertise available codings") {
      val codings = Vector(Coding.Gzip, Coding.Deflate, Coding.Brotli, Coding.Zstd).filter(Compression.codingAvailable)
      val stacked = codings.foldLeft(BigBytes) { (current, coding) =>
        val algo = coding match {
          case Coding.Gzip    => CompressionAlgorithm.Gzip()
          case Coding.Deflate => CompressionAlgorithm.Deflate()
          case Coding.Brotli  => CompressionAlgorithm.Brotli()
          case Coding.Zstd    => CompressionAlgorithm.Zstd()
        }
        encodeBytes(algo, current)
      }
      val stackedHeader = codings.map(_.token).mkString(", ")
      val routes: Routes[Any] = Routes(
        Route(
          RoutePattern.GET,
          handler { (req: Request) =>
            val ae = req.headers.rawGet("accept-encoding").toOption.getOrElse("")
            responseAsResult(Response(Status.Ok, Headers("content-type" -> "text/plain"), Body.fromString(ae)))
          },
        ),
        Route(
          RoutePattern(Method.GET, "/stacked"),
          handler { (_: Request) =>
            responseAsResult(
              Response(
                Status.Ok,
                Headers("content-type" -> "text/plain", "content-encoding" -> stackedHeader),
                Body.fromArray(stacked),
              ),
            )
          },
        ),
        Route(
          RoutePattern(Method.GET, "/unknown"),
          handler { (_: Request) =>
            responseAsResult(
              Response(
                Status.Ok,
                Headers("content-type" -> "text/plain", "content-encoding" -> "compress"),
                Body.fromArray(Array[Byte](1, 2, 3)),
              ),
            )
          },
        ),
      )
      val connector           = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2C())
      withServer(connector, routes) { port =>
        val clientConfig = ClientConfig()
        val expectedAe   = Compression.acceptEncodingValue(clientConfig.responseDecompression)
        val driver       = LoomH2ClientDriver(clientConfig)
        val pooled       = PooledLoomH2Client(clientConfig)
        try {
          val aeResp                 = driver.send(Request.get(url(port, "/")))
          val stackedResp            = driver.send(Request.get(url(port, "/stacked")))
          val pooledStacked          = pooled.send(Request.get(url(port, "/stacked")))
          val callerSet              = driver.send(Request.get(url(port, "/")).addHeader("accept-encoding", "identity"))
          val looseConfig            = ClientConfig(responseDecompression = DecompressionConfig.clientDefault)
          val loose                  = LoomH2ClientDriver(looseConfig).send(Request.get(url(port, "/unknown")))
          val strictConfig           = ClientConfig(
            responseDecompression = DecompressionConfig.clientDefault.copy(unknownCoding = UnknownCodingPolicy.Reject),
          )
          val strictFailure          =
            try {
              LoomH2ClientDriver(strictConfig).send(Request.get(url(port, "/unknown")))
              None
            } catch {
              case e: IOException => Some(e)
              case _: Throwable   => None
            }
          val strictPooled           = PooledLoomH2Client(
            strictConfig.copy(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)),
          )
          val pooledErrorAndRecovery =
            try {
              val rejected  =
                try {
                  strictPooled.send(Request.get(url(port, "/unknown")))
                  false
                } catch {
                  case _: IOException => true
                  case _: Throwable   => false
                }
              val released  = strictPooled.stats.checkedOut == 0
              val recovered = strictPooled.send(Request.get(url(port, "/stacked")))
              rejected && released && recovered.body.toArray.sameElements(BigBytes) &&
              strictPooled.stats.checkedOut == 0
            } finally strictPooled.close()
          assertTrue(
            expectedAe.isDefined,
            aeResp.body.asString() == expectedAe.get,
            callerSet.body.asString() == "identity",
            stackedResp.status == Status.Ok,
            !stackedResp.headers.has("content-encoding"),
            stackedResp.body.toArray.sameElements(BigBytes),
            pooledStacked.body.toArray.sameElements(BigBytes),
            loose.body.toArray.sameElements(Array[Byte](1, 2, 3)),
            strictFailure.isDefined,
            pooledErrorAndRecovery,
          )
        } finally pooled.close()
      }
    },
    test("client decompression cap and strict unknown encoding fail on the JDK h11 leg") {
      val routes: Routes[Any] = Routes(
        Route(
          RoutePattern.GET,
          handler { (_: Request) =>
            responseAsResult(Response(Status.Ok, Headers("content-type" -> "text/plain"), Body.fromString(BigText)))
          },
        ),
        Route(
          RoutePattern(Method.GET, "/unknown"),
          handler { (_: Request) =>
            responseAsResult(
              Response(
                Status.Ok,
                Headers("content-type" -> "text/plain", "content-encoding" -> "compress"),
                Body.fromArray(Array[Byte](1, 2, 3)),
              ),
            )
          },
        ),
      )
      val connector           = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H1C(),
        responseCompression = ResponseCompressionConfig.default,
      )
      withServer(connector, routes) { port =>
        val capped        = JavaH2Client.h11(
          ClientConfig(maxResponseBodySize = 1024L),
        )
        val capFailure    =
          try {
            capped.send(Request.get(url(port, "/")))
            None
          } catch {
            case e: ResponseBodyTooLarge => Some(e)
            case _: Throwable            => None
          }
        val strict        = JavaH2Client.h11(
          ClientConfig(
            responseDecompression = DecompressionConfig.clientDefault.copy(unknownCoding = UnknownCodingPolicy.Reject),
          ),
        )
        val strictFailure =
          try {
            strict.send(Request.get(url(port, "/unknown")))
            None
          } catch {
            case e: IOException => Some(e)
            case _: Throwable   => None
          }
        assertTrue(
          capFailure.exists(_.maxBytes == 1024L),
          strictFailure.isDefined,
        )
      }
    },
    test("H1 client leg decodes stacked responses and preserves caller Accept-Encoding") {
      val codings = Vector(Coding.Gzip, Coding.Deflate, Coding.Brotli, Coding.Zstd).filter(Compression.codingAvailable)
      val stacked = codings.foldLeft(BigBytes) { (current, coding) =>
        val algo = coding match {
          case Coding.Gzip    => CompressionAlgorithm.Gzip()
          case Coding.Deflate => CompressionAlgorithm.Deflate()
          case Coding.Brotli  => CompressionAlgorithm.Brotli()
          case Coding.Zstd    => CompressionAlgorithm.Zstd()
        }
        encodeBytes(algo, current)
      }
      val routes: Routes[Any] = Routes(
        Route(
          RoutePattern.GET,
          handler { (req: Request) =>
            val ae = req.headers.rawGet("accept-encoding").toOption.getOrElse("")
            responseAsResult(Response(Status.Ok, Headers("content-type" -> "text/plain"), Body.fromString(ae)))
          },
        ),
        Route(
          RoutePattern(Method.GET, "/stacked"),
          handler { (_: Request) =>
            responseAsResult(
              Response(
                Status.Ok,
                Headers(
                  "content-type"     -> "text/plain",
                  "content-encoding" -> codings.map(_.token).mkString(", "),
                ),
                Body.fromArray(stacked),
              ),
            )
          },
        ),
      )
      val connector = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H1C(),
        responseCompression = ResponseCompressionConfig.disabled,
      )
      withServer(connector, routes) { port =>
        val client      = JavaH2Client.h11(ClientConfig())
        val expectedAe  = Compression.acceptEncodingValue(ClientConfig().responseDecompression)
        val aeResp      = client.send(Request.get(url(port, "/")))
        val stackedResp = client.send(Request.get(url(port, "/stacked")))
        assertTrue(
          expectedAe.isDefined,
          aeResp.body.asString() == expectedAe.get,
          stackedResp.status == Status.Ok,
          !stackedResp.headers.has("content-encoding"),
          stackedResp.body.toArray.sameElements(BigBytes),
        )
      }
    },
  ) @@ sequential
}
