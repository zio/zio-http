package zio.http

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedTrustManager

import zio._
import zio.blocks.config.Secret
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

/**
 * Client proxy support across every JVM contract: Loom H2C/TLS CONNECT tunnels
 * (pooled and one-shot), proxy auth and custom CONNECT headers, pooled
 * tunnel/connection reuse, fail-fast non-2xx/malformed proxy responses with no
 * direct fallback, pool-close cleanup, and the JDK leg through a CONNECT proxy
 * (including challenge-driven proxy auth).
 */
object ProxySpec extends ZIOSpecDefault {

  private val TestCert =
    """-----BEGIN CERTIFICATE-----
MIIDXTCCAkWgAwIBAgIIFmlxlymbftowDQYJKoZIhvcNAQEMBQAwXTELMAkGA1UE
BhMCVVMxDTALBgNVBAgTBFRlc3QxDTALBgNVBAcTBFRlc3QxDTALBgNVBAoTBFRl
c3QxDTALBgNVBAsTBFRlc3QxEjAQBgNVBAMTCWxvY2FsaG9zdDAeFw0yNjA2MzAy
MjA1NTlaFw0yNzA2MzAyMjA1NTlaMF0xCzAJBgNVBAYTAlVTMQ0wCwYDVQQIEwRU
ZXN0MQ0wCwYDVQQHEwRUZXN0MQ0wCwYDVQQKEwRUZXN0MQ0wCwYDVQQLEwRUZXN0
MRIwEAYDVQQDEwlsb2NhbGhvc3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEK
AoIBAQDihzLu4ln5ta1Rgac4J3GsWMLWVjMoud5NiZczB7RLHQx+yt1uYhDqc8HT
gzkEBU8lel1IdEMP+m4Y/tVZLrjMaH6lvjbLSQLjdgIsvtqeHmTfMBcCTr9E+r4k
Lhtc1utAOpL18DPBxXEQ7ib2MAtxjLXJQIU/Zh4GJNfbJ69IjFF/PTZUZsIWmJxB
zR9M+2NN1y0gtH6FpdQepQeFaeCJ43652NIKGAuM/w4G2DYSBUsHb/WsMc5QZm0M
DQ6Gy9E76jyghywdkUPw7dnioqzUhbCIZ8eXiL4YbJ6n9eeWvVrGyAWGBYstYEJq
OrR2KbGcd57R3ZvAkPcHIdIy+WO9AgMBAAGjITAfMB0GA1UdDgQWBBT8SbyNOu1I
6jQLbe4/D888GtPHeTANBgkqhkiG9w0BAQwFAAOCAQEAoa31bUJ541BZn321u3K8
XYfdFlTy3zLF4E7OlC9ygepgMKFmntQOnfg19rKgZO+VkQ8kBusgo/jiavjrQIDw
2tTwKel+kN1STaLt5xEWMQsGbGvT7iSejin3wFSxMIrbWKtSOc3Li0AmbdERJ37L
QAYSxLK+vU4BTT/whdI223xeFLQGYFhMyTag09Osw1WLUUZRvLh1FPeV5P5dWpzc
dpBrxWvWGRl2+Nle0zAQNznhfn8ydP/7K3Lv/f3qQ48EgXmSDdhvSUfX24CLVLXk
mETcQb+xmaWObOxkaK0iWGoQWPs2UFKVHPDmUlsYSt0ePGsiu1uEbgWrfr+6vBdx
Wg==
-----END CERTIFICATE-----"""

  private val TestKey =
    """-----BEGIN PRIVATE KEY-----
MIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKYwggSiAgEAAoIBAQDihzLu4ln5ta1R
gac4J3GsWMLWVjMoud5NiZczB7RLHQx+yt1uYhDqc8HTgzkEBU8lel1IdEMP+m4Y
/tVZLrjMaH6lvjbLSQLjdgIsvtqeHmTfMBcCTr9E+r4kLhtc1utAOpL18DPBxXEQ
7ib2MAtxjLXJQIU/Zh4GJNfbJ69IjFF/PTZUZsIWmJxBzR9M+2NN1y0gtH6FpdQe
pQeFaeCJ43652NIKGAuM/w4G2DYSBUsHb/WsMc5QZm0MDQ6Gy9E76jyghywdkUPw
7dnioqzUhbCIZ8eXiL4YbJ6n9eeWvVrGyAWGBYstYEJqOrR2KbGcd57R3ZvAkPcH
IdIy+WO9AgMBAAECggEABLbzpG0pmjzhwpSEOnL3trKSO4vHvM1BhzOZ5gH/CqEs
JWdrfGSmHXsTSaethBvoLcuCLYPd8XMw32xOXHDQf9Cc8i4nTcvTN5C5Mt02B5xy
VQLXN8ET0ge19WLQRvpiIxAVBvFc4meNluCeBvmxA0f+cJXbMBqb/Vy+8Vy+FTBs
a3lthG4BVP7/q2SAUbxFQnajSGYHIW7bMKQUThKEPztffiv3pvws2nmSj3A/Ge99
eBRySh9fE2N46QcfAZ7TRMrU+nR6UpH7aBTL0h3T8qTVn/1HdYQyJBtIqhEVFHYZ
q93JkaZJP8Plhvq5gcnrjG1kLBF+w5Uh5d1l5/RqsQKBgQDzgQmCqYIDxWNE1R/d
zL43DOWc0/xA04vVR9NoFr22Yydzv17u34a21LG/TfH3byDSUqd9luKaNy0pykSD
79Vsycg2Bejk5LiZX/5rrX/OGs17Zi2KrQE6DvXdTQOkSaveU7zVKZKyck7mgreW
wXivdVKfqaTrizx68/y94WsY3wKBgQDuJyVAdO4sHJhQOBfp/wCNVfu/BqfQMJpA
/37dVt7HeiMh9hKx0IMY6iVTCXOoFIR9SpH4uiiw8/WkAfcUld4zuE68ymRTaZY7
EgX4i+ltRrXnp1Ac3FSHu972Z2GIFCqcXJ+Qj4aShw1c3bSSuU2pIDYmrAmcfKtK
tu/SAApq4wKBgCBnLm3Nwrhfvur89WWdhj5rH+7zoqC5xeTWzwIN7KbloO1dLPPa
mOGhghmz9Jv5lMOILjOfLX5aE095VA6+jocQfuz5cllrOklmpcOMbfJuTKO8IBlR
FlW0gfE1+2MUTqOiPwGaq6PFZEx2XpnYGwg2M419lK2ndJ/j8eEOqyK/AoGAGDG9
5Rh8Ads91hh8xXb0lWdA1h1U+x+U7DmIp+/lXhqYayDWsV3fk65l8FOrfk3nT9s9
jSlMbP273NeeRGcdVd/JkAB3xMmbS5D/Lkr4gfOHE2u6BdSUed2qPxotnGeAFLaM
N2F9aHFz+BVF/Qn6S85L8g3URCOeO07uekUqycUCgYBsnu7/9m00ZqP9GUyvVzRr
Br3/KmT2lozjcl/DpalWSKCZIW0lYgKYaiWEc165D4vj/ZBhHO7OPGeT2jqHk4/W
YdZ72W2776kWb4YTEdmJPNwgZIVFzcSZXzn8TKnCnwbHEilz51GFrMH1ZJNvLK3Q
tylLU8iZnM9E7+/GSVghdQ==
-----END PRIVATE KEY-----"""

  def spec: Spec[TestEnvironment & Scope, Any] =
    suite("ProxySpec")(
      test("PooledLoomH2Client h2c goes through CONNECT proxy and reuses one tunnel/connection") {
        withLoomServer(hostEchoRoutes()) { originPort =>
          withStubProxy() { proxy =>
            ZIO.attemptBlocking {
              val config                                             = ClientConfig(
                proxy = Some(ProxyConfig("127.0.0.1", proxy.port)),
                pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
              )
              val pool                                               = PooledLoomH2Client(config)
              val target                                             = s"127.0.0.1:$originPort"
              val (firstStatus, firstVersion, firstBody, secondBody) =
                try {
                  val first  = pool.send(Request.get(absUrl(s"http://$target/echo")))
                  val data   = (first.status, first.version, textOf(first))
                  val second = pool.send(Request.get(absUrl(s"http://$target/echo")))
                  (data._1, data._2, data._3, textOf(second))
                } finally pool.close()
              val cleaned = ProxyTestSupport.awaitCondition(3000L)(proxy.activeTunnels.get() == 0)
              val requests                                           = proxy.requestList
              proof(
                s"pooled-proxy requests=$requests tunnels=${proxy.tunnels.get()} " +
                  s"active=${proxy.activeTunnels.get()} cleaned=$cleaned",
              )
              (firstStatus, firstVersion, firstBody, secondBody, requests, proxy.tunnels.get(), cleaned)
            }.map { case (status, version, firstBody, secondBody, requests, tunnels, cleaned) =>
              val target = s"127.0.0.1:$originPort"
              assertTrue(
                status == Status.Ok,
                version == Version.`HTTP/2.0`,
                firstBody == target,
                secondBody == target,
                requests.size == 1,
                requests.head.target == target,
                requests.head.header("host").contains(target),
                requests.head.header("proxy-authorization").isEmpty,
                tunnels == 1,
                cleaned,
              )
            }
          }
        }
      },
      test("LoomH2ClientDriver h2c goes through CONNECT proxy") {
        withLoomServer(hostEchoRoutes()) { originPort =>
          withStubProxy() { proxy =>
            ZIO.attemptBlocking {
              val config   = ClientConfig(proxy = Some(ProxyConfig("127.0.0.1", proxy.port)))
              val response = LoomH2ClientDriver(config).send(
                Request.get(absUrl(s"http://127.0.0.1:$originPort/echo")),
              )
              (textOf(response), response.status, response.version, proxy.requestList, proxy.tunnels.get())
            }.map { case (body, status, version, requests, tunnels) =>
              val target = s"127.0.0.1:$originPort"
              assertTrue(
                body == target,
                status == Status.Ok,
                version == Version.`HTTP/2.0`,
                requests.size == 1,
                requests.head.target == target,
                requests.head.header("host").contains(target),
                tunnels == 1,
              )
            }
          }
        }
      },
      test("TLS H2 pooled and one-shot legs tunnel through CONNECT proxy with origin SNI/hostname") {
        withStrictH2Server(hostEchoRoutes()) { originPort =>
          withStubProxy() { proxy =>
            ZIO.attemptBlocking {
              val config  = ClientConfig(
                proxy = Some(ProxyConfig("127.0.0.1", proxy.port)),
                alpn = ClientAlpnPolicy.StrictH2,
                pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
              )
              val ctx     = trustAllSslContext()
              val pool    = PooledLoomH2Client(config, ctx)
              val target  = s"127.0.0.1:$originPort"
              val pooled  =
                try {
                  val response = pool.send(Request.get(absUrl(s"https://$target/echo")))
                  (response.status, response.version, textOf(response))
                } finally pool.close()
              val driver  = LoomH2ClientDriver(config, ctx)
              val oneShot = driver.send(Request.get(absUrl(s"https://$target/echo")))
              val cleaned = ProxyTestSupport.awaitCondition(3000L)(proxy.activeTunnels.get() == 0)
              (
                pooled,
                oneShot.status,
                oneShot.version,
                textOf(oneShot),
                proxy.requestList,
                proxy.tunnels.get(),
                cleaned,
              )
            }.map { case (pooled, oneStatus, oneVersion, oneBody, requests, tunnels, cleaned) =>
              val target = s"127.0.0.1:$originPort"
              assertTrue(
                pooled._1 == Status.Ok,
                pooled._2 == Version.`HTTP/2.0`,
                pooled._3 == target,
                oneStatus == Status.Ok,
                oneVersion == Version.`HTTP/2.0`,
                oneBody == target,
                requests.size == 2,
                requests.forall(_.target == target),
                requests.forall(_.header("host").contains(target)),
                tunnels == 2,
                cleaned,
              )
            }
          }
        }
      },
      test("ProxyConfig.fromUrl rejects https proxy URL before connecting and sends no credentials") {
        withStubProxy() { proxy =>
          ZIO.attemptBlocking {
            val error    =
              try {
                ProxyConfig.fromUrl(s"https://user:secret@127.0.0.1:${proxy.port}")
                null
              } catch {
                case failure: Throwable => failure
              }
            val requests = proxy.requestList
            val accepted = proxy.acceptedConnections.get()
            (error, requests, accepted)
          }.map { case (error, requests, accepted) =>
            proof(
              s"https-proxy-rejected error=${Option(error).map(e => e.getClass.getSimpleName + ":" + e.getMessage)} " +
                s"requests=$requests accepted=$accepted",
            )
            assertTrue(
              error.isInstanceOf[IllegalArgumentException],
              Option(error.getMessage).exists(_.toLowerCase(java.util.Locale.ROOT).contains("https")),
              requests.isEmpty,
              accepted == 0,
            )
          }
        }
      },
      test("ProxyConfig auth and custom headers reach the CONNECT request") {
        withLoomServer(hostEchoRoutes()) { originPort =>
          withStubProxy(ProxyTestSupport.StubProxyConfig(expectedAuthorization = Some("Basic dXNlcjpwYXNz"))) { proxy =>
            ZIO.attemptBlocking {
              val proxyConfig = ProxyConfig(
                host = "127.0.0.1",
                port = proxy.port,
                username = Some("user"),
                password = Some("pass"),
                headers = Map("X-Proxy-Token" -> "secret", "X-Custom-Header" -> "value"),
              )
              val driver      = LoomH2ClientDriver(ClientConfig(proxy = Some(proxyConfig)))
              val response    = driver.send(
                Request.get(absUrl(s"http://127.0.0.1:$originPort/echo")),
              )
              (response.status, textOf(response), proxy.requestList, proxy.tunnels.get())
            }.map { case (status, body, requests, tunnels) =>
              val target = s"127.0.0.1:$originPort"
              assertTrue(
                status == Status.Ok,
                body == target,
                requests.size == 1,
                requests.head.header("proxy-authorization").contains("Basic dXNlcjpwYXNz"),
                requests.head.header("x-proxy-token").contains("secret"),
                requests.head.header("x-custom-header").contains("value"),
                tunnels == 1,
              )
            }
          }
        }
      },
      test("non-2xx proxy response fails with IOException naming status and never connects direct") {
        withTripwireServer { (tripwirePort, acceptedDirect) =>
          withStubProxy(ProxyTestSupport.StubProxyConfig(expectedAuthorization = Some("Basic Zm9vOmJhcg=="))) { proxy =>
            ZIO.attemptBlocking {
              val config = ClientConfig(proxy = Some(ProxyConfig("127.0.0.1", proxy.port)))
              val url    = absUrl(s"http://127.0.0.1:$tripwirePort/echo")
              val driver = failureOf(LoomH2ClientDriver(config).send(Request.get(url)))
              val pool   = PooledLoomH2Client(config)
              val pooled =
                try failureOf(pool.send(Request.get(url)))
                finally pool.close()
              (driver, pooled, proxy.requestList.size, acceptedDirect.get())
            }.map { case (driverError, pooledError, proxyRequests, direct) =>
              def is407(error: Throwable): Boolean =
                error != null &&
                  error.isInstanceOf[IOException] &&
                  Option(error.getMessage).exists(_.contains("407"))
              proof(
                s"non2xx driver=${driverError.getClass.getSimpleName}:${driverError.getMessage} " +
                  s"pooled=${pooledError.getClass.getSimpleName}:${pooledError.getMessage} " +
                  s"proxyRequests=$proxyRequests direct=$direct",
              )
              assertTrue(
                is407(driverError),
                is407(pooledError),
                proxyRequests == 2,
                direct == 0,
              )
            }
          }
        }
      },
      test("non-2xx 502 proxy response names the status") {
        withLoomServer(hostEchoRoutes()) { originPort =>
          val raw = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
          withStubProxy(ProxyTestSupport.StubProxyConfig(rawResponse = Some(raw))) { proxy =>
            ZIO.attemptBlocking {
              val config = ClientConfig(proxy = Some(ProxyConfig("127.0.0.1", proxy.port)))
              failureOf(LoomH2ClientDriver(config).send(Request.get(absUrl(s"http://127.0.0.1:$originPort/echo"))))
            }.map { error =>
              proof(s"bad-gateway error=${error.getClass.getSimpleName}:${error.getMessage}")
              assertTrue(
                error != null,
                error.isInstanceOf[IOException],
                Option(error.getMessage).exists(_.contains("502")),
              )
            }
          }
        }
      },
      test("malformed proxy response fails with IOException") {
        withLoomServer(hostEchoRoutes()) { originPort =>
          withStubProxy(ProxyTestSupport.StubProxyConfig(rawResponse = Some("NOT-HTTP\r\n\r\n"))) { proxy =>
            ZIO.attemptBlocking {
              val config = ClientConfig(proxy = Some(ProxyConfig("127.0.0.1", proxy.port)))
              failureOf(LoomH2ClientDriver(config).send(Request.get(absUrl(s"http://127.0.0.1:$originPort/echo"))))
            }.map { error =>
              proof(s"malformed error=${error.getClass.getSimpleName}:${error.getMessage}")
              assertTrue(
                error != null,
                error.isInstanceOf[IOException],
                Option(error.getMessage).exists(_.contains("Malformed")),
              )
            }
          }
        }
      },
      test("proxy CONNECT handshake timeout is bounded by effectiveConnectTimeout") {
        withLoomServer(hostEchoRoutes()) { originPort =>
          withStubProxy(ProxyTestSupport.StubProxyConfig(stallConnect = true)) { proxy =>
            ZIO.attemptBlocking {
              val config = ClientConfig(
                proxy = Some(ProxyConfig("127.0.0.1", proxy.port)),
                deadline = DeadlineConfig(connectTimeout = Some(java.time.Duration.ofMillis(500))),
              )
              val start  = java.lang.System.currentTimeMillis()
              val error  = failureOf(
                LoomH2ClientDriver(config).send(Request.get(absUrl(s"http://127.0.0.1:$originPort/echo"))),
              )
              (error, java.lang.System.currentTimeMillis() - start)
            }.map { case (error, elapsed) =>
              proof(s"proxy-timeout error=${error.getClass.getSimpleName}:${error.getMessage} elapsedMs=$elapsed")
              assertTrue(
                error != null,
                error.isInstanceOf[java.net.SocketTimeoutException],
                elapsed < 5000L,
              )
            }
          }
        }
      },
      test("h11 fallback leg gets the configured proxy and completes through it") {
        withH11TlsStubServer { stubPort =>
          withStubProxy() { proxy =>
            ZIO.attemptBlocking {
              val config   = ClientConfig(proxy = Some(ProxyConfig("127.0.0.1", proxy.port)))
              val driver   = LoomH2ClientDriver(config, trustAllSslContext())
              val response = driver.send(Request.get(absUrl(s"https://127.0.0.1:$stubPort/")))
              (response.status, response.version, textOf(response), proxy.requestList, proxy.tunnels.get())
            }.map { case (status, version, body, requests, tunnels) =>
              val target = s"127.0.0.1:$stubPort"
              proof(s"h11-proxy requests=$requests tunnels=$tunnels body=$body")
              assertTrue(
                status == Status.Ok,
                version == Version.`HTTP/1.1`,
                body == "h11-proxy-ok",
                requests.size == 2,
                requests.forall(_.target == target),
                tunnels == 2,
              )
            }
          }
        }
      },
      test("JDK leg connects through CONNECT proxy for TLS H2") {
        withStrictH2Server(hostEchoRoutes()) { originPort =>
          withStubProxy() { proxy =>
            ZIO.attemptBlocking {
              val config   = ClientConfig(
                proxy = Some(ProxyConfig("127.0.0.1", proxy.port)),
                alpn = ClientAlpnPolicy.StrictH2,
              )
              val client   = JavaH2Client(config, trustAllSslContext())
              val response = client.send(Request.get(absUrl(s"https://127.0.0.1:$originPort/echo")))
              (response.status, response.version, textOf(response), proxy.requestList, proxy.tunnels.get())
            }.map { case (status, version, body, requests, tunnels) =>
              val target = s"127.0.0.1:$originPort"
              assertTrue(
                status == Status.Ok,
                version == Version.`HTTP/2.0`,
                body == target,
                requests.size == 1,
                requests.head.target == target,
                tunnels == 1,
              )
            }
          }
        }
      },
    ) @@ sequential

  private def hostEchoRoutes(): Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.GET, "/echo"),
        handler { (request: Request) =>
          responseAsResult(Response.text(request.headers.rawGet("host").toOption.getOrElse("-")))
        },
      ),
    )

  private def textOf(response: Response): String =
    new String(response.body.toArray, StandardCharsets.UTF_8)

  private def failureOf(thunk: => Response): Throwable =
    try {
      thunk
      null
    } catch {
      case failure: Throwable => failure
    }

  private def absUrl(raw: String): URL =
    URL.parse(raw).fold(err => throw new IllegalArgumentException("Invalid test URL: " + err), identity)

  private def proof(line: String): Unit =
    println(s">> [ProxySpec] $line")

  private def withLoomServer[R](routes: Routes[Any])(
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt {
          LoomServer(Connector(bind = BindAddress.localhost(0))).serve(routes, Context.empty)
        },
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, thePort) => thePort
          case other                        => throw new AssertionError("Expected TCP: " + other)
        }
        use(port)
      }

  private def withStrictH2Server[R](routes: Routes[Any])(
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt {
          val tlsCfg = TlsConfig(
            certChain = TlsSource.PemString(Secret(TestCert)),
            privateKey = TlsSource.PemString(Secret(TestKey)),
          )
          LoomServer(Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2(tlsCfg)))
            .serve(routes, Context.empty)
        },
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, thePort) => thePort
          case other                        => throw new AssertionError("Expected TCP: " + other)
        }
        use(port)
      }

  private def withStubProxy[R](config: ProxyTestSupport.StubProxyConfig = ProxyTestSupport.StubProxyConfig())(
    use: ProxyTestSupport.StubProxy => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(ZIO.attempt(ProxyTestSupport.startStubProxy(config)))(proxy => ZIO.succeed(proxy.close()))
      .flatMap(use)

  private def withTripwireServer[R](
    use: (Int, AtomicInteger) => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt {
          val server  = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
          val count   = new AtomicInteger(0)
          val running = new AtomicBoolean(true)
          val thread  = Thread
            .ofVirtual()
            .name("proxy-tripwire")
            .start(() => {
              while (running.get()) {
                try {
                  val socket = server.accept()
                  count.incrementAndGet()
                  socket.close()
                } catch {
                  case _: java.net.SocketException => ()
                }
              }
            })
          (server, count, running, thread)
        },
      ) { case (server, _, running, thread) =>
        ZIO.succeed {
          running.set(false)
          try server.close()
          catch { case _: Throwable => () }
          thread.join(5000L)
        }
      }
      .flatMap { case (server, count, _, _) => use(server.getLocalPort, count) }

  /**
   * Minimal TLS HTTP/1.1-only stub (test-only): accepts connections, offers
   * only `http/1.1` via ALPN, reads one HTTP/1.1 request head, and replies
   * `200 h11-proxy-ok`. Raw because public LoomServer cannot serve h1.1.
   */
  private def withH11TlsStubServer[R](
    use: Int => ZIO[R, Throwable, TestResult],
  ): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt {
          val serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
          val running      = new AtomicBoolean(true)
          val acceptor     = Thread
            .ofVirtual()
            .name("proxy-h11-stub")
            .start(() => {
              while (running.get()) {
                try {
                  val raw = serverSocket.accept()
                  Thread.ofVirtual().name("proxy-h11-conn").start(() => handleH11StubConn(raw))
                } catch {
                  case _: java.net.SocketException => ()
                }
              }
            })
          (serverSocket, running, acceptor)
        },
      ) { case (serverSocket, running, acceptor) =>
        ZIO.succeed {
          running.set(false)
          try serverSocket.close()
          catch { case _: Throwable => () }
          acceptor.join(5000L)
        }
      }
      .flatMap { case (serverSocket, _, _) => use(serverSocket.getLocalPort) }

  private def handleH11StubConn(raw: Socket): Unit = {
    val tls =
      try {
        raw.setSoTimeout(10000)
        serverSslContext().getSocketFactory
          .createSocket(raw, "127.0.0.1", raw.getPort, true)
          .asInstanceOf[SSLSocket]
      } catch {
        case _: Throwable =>
          try raw.close()
          catch { case _: Throwable => () }
          return
      }
    try {
      val params = tls.getSSLParameters
      params.setApplicationProtocols(Array("http/1.1"))
      tls.setSSLParameters(params)
      tls.setUseClientMode(false)
      tls.startHandshake()
      val input  = tls.getInputStream
      readHttp1RequestHead(input)
      val body   = "h11-proxy-ok".getBytes(StandardCharsets.UTF_8)
      val head   =
        s"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n"
      val out    = tls.getOutputStream
      out.write(head.getBytes(StandardCharsets.US_ASCII))
      out.write(body)
      out.flush()
    } catch {
      case _: Throwable => ()
    } finally {
      try tls.close()
      catch { case _: Throwable => () }
    }
  }

  private def readHttp1RequestHead(input: java.io.InputStream): Unit = {
    val buffer = new java.io.ByteArrayOutputStream()
    var seen   = 0
    var done   = false
    while (!done && buffer.size() < 65536) {
      val next = input.read()
      if (next < 0) done = true
      else {
        buffer.write(next)
        seen += 1
        val bytes = buffer.toByteArray
        if (
          seen >= 4 &&
          bytes(seen - 4) == '\r'.toByte &&
          bytes(seen - 3) == '\n'.toByte &&
          bytes(seen - 2) == '\r'.toByte &&
          bytes(seen - 1) == '\n'.toByte
        ) done = true
      }
    }
  }

  private def serverSslContext(): SSLContext = {
    val certs     =
      CertificateFactory
        .getInstance("X.509")
        .generateCertificates(new ByteArrayInputStream(TestCert.getBytes(StandardCharsets.UTF_8)))
    val keyBytes  = Base64.getDecoder.decode(
      TestKey.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", ""),
    )
    val key       = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(keyBytes))
    val store     = KeyStore.getInstance(KeyStore.getDefaultType)
    store.load(null, Array.emptyCharArray)
    val certArray = certs.toArray(new Array[java.security.cert.Certificate](0))
    store.setKeyEntry("stub", key, Array.emptyCharArray, certArray)
    val kmf       = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm)
    kmf.init(store, Array.emptyCharArray)
    val ctx       = SSLContext.getInstance("TLS")
    ctx.init(kmf.getKeyManagers, null, new SecureRandom())
    ctx
  }

  private def trustAllSslContext(): SSLContext = {
    val trustAll = Array[TrustManager](new X509ExtendedTrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
      override def checkClientTrusted(
        chain: Array[X509Certificate],
        authType: String,
        e: javax.net.ssl.SSLEngine,
      ): Unit =
        ()
      override def checkServerTrusted(
        chain: Array[X509Certificate],
        authType: String,
        e: javax.net.ssl.SSLEngine,
      ): Unit =
        ()
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
    })
    val ctx      = SSLContext.getInstance("TLS")
    ctx.init(null, trustAll, new SecureRandom())
    ctx
  }
}
