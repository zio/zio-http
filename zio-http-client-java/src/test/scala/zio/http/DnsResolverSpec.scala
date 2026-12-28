package zio.http

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters._

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

/**
 * Pluggable DNS resolver contract for the Loom legs: fake resolvers map bogus
 * hostnames to loopback while the original hostname stays on the wire (`Host` /
 * `:authority`), multiple resolved addresses fall back in order, resolver
 * failures surface, the system default works with localhost, and the proxy path
 * resolves only the proxy host (never the origin) locally.
 */
object DnsResolverSpec extends ZIOSpecDefault {

  private final class RecordingResolver(lookup: String => List[InetAddress]) extends ClientDnsResolver {
    private val recorded = new ConcurrentLinkedQueue[String]()

    override def resolve(host: String): List[InetAddress] = {
      recorded.add(host)
      lookup(host)
    }

    def calls: List[String] = recorded.asScala.toList
  }

  def spec: Spec[TestEnvironment & Scope, Any] =
    suite("DnsResolverSpec")(
      test("PooledLoomH2Client resolves a bogus host via injected resolver and preserves Host/:authority") {
        withLoomServer(hostEchoRoutes()) { port =>
          ZIO.attemptBlocking {
            val resolver = new RecordingResolver(host =>
              if (host == "origin.test") List(InetAddress.getByName("127.0.0.1"))
              else throw new UnknownHostException(host),
            )
            val pool     = PooledLoomH2Client(
              ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)),
              resolver,
            )
            try {
              val response = pool.send(Request.get(absUrl(s"http://origin.test:$port/echo")))
              (response.status, textOf(response), resolver.calls)
            } finally pool.close()
          }.map { case (status, body, calls) =>
            proof(s"pooled-dns body=$body calls=$calls")
            assertTrue(
              status == Status.Ok,
              body == s"origin.test:$port",
              calls == List("origin.test"),
            )
          }
        }
      },
      test("LoomH2ClientDriver resolves a bogus host via injected resolver and preserves Host/:authority") {
        withLoomServer(hostEchoRoutes()) { port =>
          ZIO.attemptBlocking {
            val resolver = new RecordingResolver(host =>
              if (host == "driver.test") List(InetAddress.getByName("127.0.0.1"))
              else throw new UnknownHostException(host),
            )
            val driver   = LoomH2ClientDriver(ClientConfig(), resolver)
            val response = driver.send(Request.get(absUrl(s"http://driver.test:$port/echo")))
            (response.status, textOf(response), resolver.calls)
          }.map { case (status, body, calls) =>
            proof(s"driver-dns body=$body calls=$calls")
            assertTrue(
              status == Status.Ok,
              body == s"driver.test:$port",
              calls == List("driver.test"),
            )
          }
        }
      },
      test("multiple resolved addresses fall back in order when the first is unreachable") {
        withLoomServer(hostEchoRoutes()) { port =>
          ZIO.attemptBlocking {
            val badThenGood = List(
              InetAddress.getByName("127.0.0.2"),
              InetAddress.getByName("127.0.0.1"),
            )
            val resolver    = new RecordingResolver(_ => badThenGood)
            val driver      = LoomH2ClientDriver(ClientConfig(), resolver)
            val response    = driver.send(Request.get(absUrl(s"http://multi.test:$port/echo")))
            val pool        = PooledLoomH2Client(
              ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)),
              resolver,
            )
            val pooled      =
              try pool.send(Request.get(absUrl(s"http://multi.test:$port/echo")))
              finally pool.close()
            (response.status, textOf(response), pooled.status, textOf(pooled), resolver.calls)
          }.map { case (driverStatus, driverBody, poolStatus, poolBody, calls) =>
            proof(s"multi-addr driver=$driverBody pool=$poolBody calls=$calls")
            assertTrue(
              driverStatus == Status.Ok,
              driverBody == s"multi.test:$port",
              poolStatus == Status.Ok,
              poolBody == s"multi.test:$port",
              calls == List("multi.test", "multi.test"),
            )
          }
        }
      },
      test("resolver failure surfaces as UnknownHostException for both Loom legs") {
        ZIO.attemptBlocking {
          val resolver    = new RecordingResolver(host => throw new UnknownHostException("dns boom: " + host))
          val url         = absUrl("http://unresolvable.test:80/echo")
          val driverError = failureOf(LoomH2ClientDriver(ClientConfig(), resolver).send(Request.get(url)))
          val pool        = PooledLoomH2Client(
            ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)),
            resolver,
          )
          val poolError   =
            try failureOf(pool.send(Request.get(url)))
            finally pool.close()
          (driverError, poolError, resolver.calls)
        }.map { case (driverError, poolError, calls) =>
          proof(
            s"dns-failure driver=${driverError.getClass.getSimpleName}:${driverError.getMessage} " +
              s"pool=${poolError.getClass.getSimpleName}:${poolError.getMessage}",
          )
          assertTrue(
            driverError.isInstanceOf[UnknownHostException],
            poolError.isInstanceOf[UnknownHostException],
            Option(driverError.getMessage).exists(_.contains("dns boom")),
            calls == List("unresolvable.test", "unresolvable.test"),
          )
        }
      },
      test("ClientDnsResolver.apply treats an empty resolution as unknown host") {
        val resolver = ClientDnsResolver(_ => Nil)
        var error    = Option.empty[Throwable]
        try resolver.resolve("empty.test")
        catch { case failure: Throwable => error = Some(failure) }
        assertTrue(error.exists(_.isInstanceOf[UnknownHostException]))
      },
      test("system resolver default works with localhost on both Loom legs") {
        withLoomServer(hostEchoRoutes()) { port =>
          ZIO.attemptBlocking {
            val driver   = LoomH2ClientDriver(ClientConfig())
            val response = driver.send(Request.get(absUrl(s"http://localhost:$port/echo")))
            val pool     = PooledLoomH2Client(
              ClientConfig(pool = PoolConfig(maxPerHost = 1, maxTotal = 1)),
            )
            val pooled   =
              try pool.send(Request.get(absUrl(s"http://localhost:$port/echo")))
              finally pool.close()
            (response.status, textOf(response), pooled.status, textOf(pooled))
          }.map { case (driverStatus, driverBody, poolStatus, poolBody) =>
            proof(s"system-dns driver=$driverBody pool=$poolBody")
            assertTrue(
              driverStatus == Status.Ok,
              driverBody == s"localhost:$port",
              poolStatus == Status.Ok,
              poolBody == s"localhost:$port",
            )
          }
        }
      },
      test("proxy path resolves only the proxy host, never the origin locally") {
        withLoomServer(hostEchoRoutes()) { originPort =>
          val proxyConfig = ProxyTestSupport.StubProxyConfig(
            overrideTarget = Some(new InetSocketAddress("127.0.0.1", originPort)),
          )
          ZIO
            .acquireRelease(ZIO.attempt(ProxyTestSupport.startStubProxy(proxyConfig)))(p => ZIO.succeed(p.close()))
            .flatMap { proxy =>
              ZIO.attemptBlocking {
                val resolver = new RecordingResolver(host =>
                  if (host == "proxy.test") List(InetAddress.getByName("127.0.0.1"))
                  else throw new UnknownHostException("origin must not be resolved locally: " + host),
                )
                val config   = ClientConfig(
                  proxy = Some(ProxyConfig("proxy.test", proxy.port)),
                  pool = PoolConfig(maxPerHost = 1, maxTotal = 1),
                )
                val pool     = PooledLoomH2Client(config, resolver)
                try {
                  val response = pool.send(Request.get(absUrl(s"http://origin.test:$originPort/echo")))
                  (response.status, textOf(response), resolver.calls, proxy.requestList)
                } finally pool.close()
              }.map { case (status, body, calls, requests) =>
                val target = s"origin.test:$originPort"
                proof(s"proxy-dns body=$body calls=$calls requests=$requests")
                assertTrue(
                  status == Status.Ok,
                  body == target,
                  calls == List("proxy.test"),
                  requests.size == 1,
                  requests.head.target == target,
                  requests.head.header("host").contains(target),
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
    println(s">> [DnsResolverSpec] $line")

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
}
