package zio.http.h1

import java.nio.charset.StandardCharsets

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
  Handler,
  LoomServer,
  Method,
  Protocol,
  Request,
  Response,
  Route,
  Routes,
  Status,
  TlsConfig,
  TlsSource,
  handler,
}

/**
 * H1 over TLS smoke coverage: a real `Protocol.H1(tls)` server on an ephemeral
 * loopback port, with raw ALPN-negotiated TLS clients.
 *
 * Pins the H1-over-TLS contract: origin-form requests resolve to the `https`
 * scheme, request/response bodies round-trip unchanged, TLS version pins flow
 * through the listener, and mTLS rejects a peer without a client certificate
 * while serving an authenticated one.
 */
object H1TlsSmokeSpec extends ZIOSpecDefault {

  private val RootBody = "h1-tls-ok"

  private val routes: Routes[Any] = Routes(
    Route(
      RoutePattern.GET,
      handler { (_: Request) =>
        responseAsResult(Response(status = Status.Ok, body = Body.fromString(RootBody)))
      },
    ),
    Route(
      RoutePattern(Method.GET, "/scheme"),
      handler { (req: Request) =>
        val scheme = req.url.scheme.map(_.text).getOrElse("none")
        responseAsResult(Response(status = Status.Ok, body = Body.fromString(scheme)))
      },
    ),
    Route(
      RoutePattern(Method.POST, "/echo"),
      handler { (req: Request) =>
        responseAsResult(Response(status = Status.Ok, body = Body.fromChunk(req.body.toChunk)))
      },
    ),
  )

  private def h1TlsConfig(
    tlsVersions: List[String] = List("TLSv1.3", "TLSv1.2"),
    requireClientAuth: Boolean = false,
    trustCertChain: Option[TlsSource] = None,
  ): TlsConfig =
    zio.http.TlsAlpnFixtures.tlsConfig(
      alpnProtocols = List("http/1.1"),
      tlsVersions = tlsVersions,
      requireClientAuth = requireClientAuth,
      trustCertChain = trustCertChain,
    )

  private def withH1Tls[R](
    tls: TlsConfig,
  )(use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt {
          val connector = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1(tls))
          LoomServer(connector).serve(routes, Context.empty)
        },
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, value) => value
          case other                      => throw new AssertionError("Expected TCP binding: " + other)
        }
        use(port)
      }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1TlsSmokeSpec")(
      test("GET over TLS negotiates http/1.1 and returns the route body") {
        withH1Tls(h1TlsConfig()) { port =>
          ZIO.attemptBlocking {
            val (negotiated, status, body) =
              zio.http.TlsAlpnFixtures.rawTlsH1Get(port, Array("http/1.1"), "/")
            assertTrue(negotiated == "http/1.1", status == 200, body == RootBody)
          }
        }
      },
      test("origin-form request URL scheme is https over TLS") {
        withH1Tls(h1TlsConfig()) { port =>
          ZIO.attemptBlocking {
            val (negotiated, status, body) =
              zio.http.TlsAlpnFixtures.rawTlsH1Get(port, Array("http/1.1"), "/scheme")
            assertTrue(negotiated == "http/1.1", status == 200, body == "https")
          }
        }
      },
      test("POST body round-trips over TLS") {
        withH1Tls(h1TlsConfig()) { port =>
          ZIO.attemptBlocking {
            val payload                    = "h1-tls-echo-body"
            val request                    =
              "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\nContent-Length: " +
                payload.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + payload
            val (negotiated, status, body) =
              zio.http.TlsAlpnFixtures.rawTlsRequest(port, Array("http/1.1"), request)
            assertTrue(negotiated == "http/1.1", status == 200, body == payload)
          }
        }
      },
      test("pinned TLSv1.3 is negotiated and a TLSv1.2-only client is rejected") {
        withH1Tls(h1TlsConfig(tlsVersions = List("TLSv1.3"))) { port =>
          ZIO.attemptBlocking {
            val (sessionProtocol, negotiated) =
              zio.http.TlsAlpnFixtures.handshakeWithProtocol(
                port,
                Array("http/1.1"),
                Array("TLSv1.3", "TLSv1.2"),
              )
            (sessionProtocol, negotiated)
          }.flatMap { case (sessionProtocol, negotiated) =>
            ZIO
              .attemptBlocking(
                zio.http.TlsAlpnFixtures.handshakeWithProtocol(port, Array("http/1.1"), Array("TLSv1.2")),
              )
              .exit
              .map { exit =>
                val rejectedAtTls = exit match {
                  case Exit.Failure(cause) => cause.failures.exists(_.isInstanceOf[javax.net.ssl.SSLException])
                  case _                   => false
                }
                assertTrue(
                  sessionProtocol == "TLSv1.3",
                  negotiated == "http/1.1",
                  exit.isFailure,
                  rejectedAtTls,
                )
              }
          }
        }
      },
      test("mTLS rejects a peer without a certificate and serves one presenting a trusted certificate") {
        val tls = h1TlsConfig(
          requireClientAuth = true,
          trustCertChain = Some(TlsSource.PemString(zio.blocks.config.Secret(zio.http.TlsAlpnFixtures.TestCert))),
        )
        withH1Tls(tls) { port =>
          ZIO.attemptBlocking {
            val unauthenticatedServed      =
              try {
                val (_, status, _) = zio.http.TlsAlpnFixtures.rawTlsH1Get(port, Array("http/1.1"), "/")
                status == 200
              } catch {
                case _: javax.net.ssl.SSLException => false
                case _: java.io.EOFException       => false
                case _: java.net.SocketException   => false
                case _: java.io.IOException        => false
              }
            val clientCtx                  = zio.http.TlsAlpnFixtures.mtlsClientContext(
              zio.http.TlsAlpnFixtures.TestCert,
              zio.http.TlsAlpnFixtures.TestKey,
            )
            val (negotiated, status, body) =
              zio.http.TlsAlpnFixtures.rawTlsH1Get(port, Array("http/1.1"), "/", clientCtx)
            (unauthenticatedServed, negotiated, status, body)
          }.map { case (unauthenticatedServed, negotiated, status, body) =>
            assertTrue(
              !unauthenticatedServed,
              negotiated == "http/1.1",
              status == 200,
              body == RootBody,
            )
          }
        }
      },
    ) @@ sequential
}
