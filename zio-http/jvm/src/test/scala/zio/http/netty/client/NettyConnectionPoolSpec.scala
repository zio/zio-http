/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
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

package zio.http.netty.client

import java.net.{Inet4Address, Inet6Address, InetAddress, ServerSocket, Socket}

import scala.annotation.nowarn

import zio._
import zio.test.Assertion.{equalTo, hasSize}
import zio.test.TestAspect._
import zio.test._

import zio.stream.ZStream

import zio.http._
import zio.http.codec.PathCodec.trailing
import zio.http.internal._
import zio.http.netty.NettyConfig

@nowarn("msg=deprecated")
object NettyConnectionPoolSpec extends RoutesRunnableSpec {

  private val app = Routes(
    Method.POST / "streaming" -> handler((req: Request) => Response(body = Body.fromStreamChunked(req.body.asStream))),
    Method.GET / "slow"       -> handler(ZIO.sleep(1.hour).as(Response.text("done"))),
    Method.ANY / trailing     -> handler((_: Path, req: Request) => req.body.asString.map(Response.text(_))),
  ).sandbox

  private val connectionCloseHeader = Headers(Header.Connection.Close)
  private val keepAliveHeader       = Headers(Header.Connection.KeepAlive)
  private val appKeepAliveEnabled   = serve

  private val N = 64

  def connectionPoolTests(
    version: Version,
    casesByHeaders: Map[String, Headers],
  ): Spec[Scope & Client with DynamicServer, Throwable] =
    suite(version.toString)(
      casesByHeaders.map { case (name, extraHeaders) =>
        suite(name)(
          test("not streaming") {
            val res =
              ZIO.foreachPar((1 to N).toList) { idx =>
                app
                  .deploy(
                    Request(
                      method = Method.POST,
                      body = Body.fromString(idx.toString),
                      headers = extraHeaders,
                    ),
                  )
                  .flatMap(_.body.asString)
              }
            assertZIO(res)(
              equalTo(
                (1 to N).map(_.toString).toList,
              ),
            )
          } @@ nonFlaky(10),
          test("streaming request") {
            val res      = ZIO
              .foreachPar((1 to N).toList) { idx =>
                val stream = ZStream.fromIterable(List("a", "b", "c-", idx.toString), chunkSize = 1)
                app
                  .deploy(
                    Request(
                      method = Method.POST,
                      body = Body.fromCharSequenceStreamChunked(stream),
                      headers = extraHeaders,
                    ),
                  )
                  .flatMap(_.body.asString)
              }
            val expected = (1 to N).map(idx => s"abc-$idx").toList
            assertZIO(res)(equalTo(expected))
          } @@ nonFlaky(10),
          test("streaming response") {
            val res =
              ZIO.foreachPar((1 to N).toList) { idx =>
                app
                  .deploy(
                    Request(
                      method = Method.POST,
                      url = URL.root / "streaming",
                      body = Body.fromString(idx.toString),
                      headers = extraHeaders,
                    ),
                  )
                  .flatMap(_.body.asString)
              }
            assertZIO(res)(
              equalTo(
                (1 to N).map(_.toString).toList,
              ),
            )
          } @@ nonFlaky(10),
          test("streaming request and response") {
            val res      = ZIO.foreachPar((1 to N).toList) { idx =>
              val stream = ZStream.fromIterable(List("a", "b", "c-", idx.toString), chunkSize = 1)
              app
                .deploy(
                  Request(
                    method = Method.POST,
                    url = URL.root / "streaming",
                    body = Body.fromCharSequenceStreamChunked(stream),
                    headers = extraHeaders,
                  ),
                )
                .flatMap(_.body.asString)
            }
            val expected = (1 to N).map(idx => s"abc-$idx").toList
            assertZIO(res)(equalTo(expected))
          } @@ nonFlaky(10),
          test("interrupting the parallel clients") {
            val res =
              ZIO.foreachPar(1 to 16) { idx =>
                app
                  .deploy(
                    Request(
                      method = Method.GET,
                      url = URL.root / "slow",
                      body = Body.fromString(idx.toString),
                      headers = extraHeaders,
                    ),
                  )
                  .flatMap(_.body.asString)
                  .fork
                  .flatMap { fib =>
                    fib.interrupt.unit.delay(500.millis)
                  }
              }
            assertZIO(res)(hasSize(equalTo(16)))
          },
          test("interrupting the sequential clients") {
            val res =
              // ZIO.scoped {
              ZIO.foreach(1 to 16) { idx =>
                app
                  .deploy(
                    Request(
                      method = Method.GET,
                      url = URL.root / "slow",
                      body = Body.fromString(idx.toString),
                      headers = extraHeaders,
                    ),
                  )
                  .flatMap(_.body.asString)
                  .fork
                  .flatMap { fib =>
                    fib.interrupt.unit.delay(100.millis)
                  }
              }
            // }
            assertZIO(res)(hasSize(equalTo(16)))
          },
        )
      },
    )

  private def connectionPoolTimeoutTest = {
    test("client connection timeouts while in connection pool") {
      def executeRequest(idx: Int) =
        app
          .deploy(
            Request(
              method = Method.POST,
              body = Body.fromString(idx.toString),
              headers = Headers.empty,
            ),
          )
          .flatMap(_.body.asString)

      val init =
        ZIO.foreachPar((1 to N).toList)(executeRequest)

      val res =
        init *> ZIO.foreach((1 to N).toList)(executeRequest).delay(1.seconds)

      assertZIO(res)(
        equalTo(
          (1 to N).map(_.toString).toList,
        ),
      )
    }.provideSome[Client](
      Scope.default,
      ZLayer(appKeepAliveEnabled.unit),
      DynamicServer.live,
      ZLayer.succeed(Server.Config.default.idleTimeout(500.millis).onAnyOpenPort.logWarningOnFatalError(false)),
      testNettyServerConfig,
      Server.customized,
    ) @@ withLiveClock
  } + test("idle timeout is refreshed on each request") {
    val f = Handler
      .fromZIO(ZIO.succeed(Response.text("ok")).delay(150.millis))
      .toRoutes
      .deploy(Request())
      .map(_.status)
      .map(assert(_)(equalTo(Status.Ok)))

    ZIO.collectAll(List.fill(4)(f)).map(_.foldLeft(assertCompletes)(_ && _))
  }.provide(
    Scope.default,
    ZLayer(appKeepAliveEnabled.unit),
    DynamicServer.live,
    ZLayer.succeed(Server.Config.default.idleTimeout(500.millis).onAnyOpenPort.logWarningOnFatalError(false)),
    testNettyServerConfig,
    Server.customized,
    Client.live,
    ZLayer.succeed(Client.Config.default.idleTimeout(500.millis)),
    DnsResolver.default,
  ) @@ withLiveClock

  private def connectionPoolShutdownSpec =
    test("connections are closed when pool is closed") {
      ZIO
        .scoped(for {
          cfg   <- ZIO.service[ZClient.Config]
          _     <- serve
          port  <- DynamicServer.port
          pool  <- NettyConnectionPool.fromConfig(cfg.connectionPool)
          conn1 <- ZIO.scoped(
            pool.get(
              URL.Location.Absolute(Scheme.HTTP, "localhost", Some(port)),
              proxy = None,
              sslOptions = ClientSSLConfig.Default,
              maxInitialLineLength = 4096,
              maxHeaderSize = 8192,
              decompression = Decompression.No,
              idleTimeout = None,
              connectionTimeout = None,
            ),
          )
        } yield conn1)
        .map(conn => assertTrue(!conn.isOpen))
    }.provideSome[ZClient.Config](
      DynamicServer.live,
      NettyClientDriver.live.asInstanceOf[ZLayer[NettyConfig, Throwable, NettyClientDriver]],
      DnsResolver.default,
      ZLayer.succeed(NettyConfig.defaultWithFastShutdown),
      serverTestLayer,
    ) @@ withLiveClock @@ nonFlaky(10)

  private def connectionPoolIssuesSpec = {
    suite("ConnectionPoolIssuesSpec")(
      test("Reusing connections doesn't cause memory leaks") {
        Random.nextString(1024 * 1024).flatMap { text =>
          val resp = Response.text(text)
          Handler
            .succeed(resp)
            .toRoutes
            .deployAndRequest { client =>
              ZIO.foreachParDiscard(0 to 10) { _ =>
                client.batched.request(Request()).flatMap(_.body.asArray).repeatN(200)
              }
            }(Request())
            .as(assertCompletes)
        }
      } @@ ignore, // ZPool is broken in ZIO 2.1.9 should be fixed with 2.1.10
    )
  }.provide(
    Scope.default,
    ZLayer(appKeepAliveEnabled.unit),
    DynamicServer.live,
    serverTestLayer,
    Client.customized,
    ZLayer.succeed(ZClient.Config.default.dynamicConnectionPool(1, 512, 60.seconds)),
    NettyClientDriver.live,
    DnsResolver.default,
    ZLayer.succeed(NettyConfig.defaultWithFastShutdown),
  )

  def connectionPoolSpec: Spec[Any, Throwable] =
    suite("ConnectionPool")(
      suite("fixed")(
        connectionPoolTests(
          Version.Http_1_1,
          Map(
            "without connection close" -> Headers.empty,
            "with connection close"    -> connectionCloseHeader,
          ),
        ),
        connectionPoolTests(
          Version.Http_1_0,
          Map(
            "without keep-alive" -> Headers.empty,
            "with keep-alive"    -> keepAliveHeader,
          ),
        ),
        connectionPoolTimeoutTest,
        connectionPoolShutdownSpec,
      ).provide(
        Scope.default,
        ZLayer(appKeepAliveEnabled.unit),
        DynamicServer.live,
        serverTestLayer,
        Client.customized,
        ZLayer.succeed(ZClient.Config.default.fixedConnectionPool(10)),
        NettyClientDriver.live,
        DnsResolver.default,
        ZLayer.succeed(NettyConfig.defaultWithFastShutdown),
      ),
      suite("dynamic")(
        connectionPoolTests(
          Version.Http_1_1,
          Map(
            "without connection close" -> Headers.empty,
            "with connection close"    -> connectionCloseHeader,
          ),
        ),
        connectionPoolTests(
          Version.Http_1_0,
          Map(
            "without keep-alive" -> Headers.empty,
            "with keep-alive"    -> keepAliveHeader,
          ),
        ),
        connectionPoolTimeoutTest,
        connectionPoolShutdownSpec,
      ).provide(
        Scope.default,
        ZLayer(appKeepAliveEnabled.unit),
        DynamicServer.live,
        serverTestLayer,
        Client.customized,
        ZLayer.succeed(ZClient.Config.default.dynamicConnectionPool(10, 100, 100.millis)),
        NettyClientDriver.live,
        DnsResolver.default,
        ZLayer.succeed(NettyConfig.defaultWithFastShutdown),
      ),
    )

  private def acquireFromPool(pool: NettyConnectionPool, port: Int) =
    pool.get(
      URL.Location.Absolute(Scheme.HTTP, "127.0.0.1", Some(port)),
      proxy = None,
      sslOptions = ClientSSLConfig.Default,
      maxInitialLineLength = 4096,
      maxHeaderSize = 8192,
      decompression = Decompression.No,
      idleTimeout = None,
      connectionTimeout = Some(1.second),
    )

  private def connectionPoolFailureRecoverySpec(config: ConnectionPoolConfig, label: String) =
    test(s"does not replay a connection failure after the endpoint recovers ($label)") {
      val reservePort =
        ZIO.attemptBlocking {
          val socket = new ServerSocket(0)
          try socket.getLocalPort
          finally socket.close()
        }

      ZIO.scoped {
        for {
          port  <- reservePort
          pool  <- NettyConnectionPool.fromConfig(config)
          first <- acquireFromPool(pool, port).exit
          _     <- ZIO.unless(first.isFailure)(ZIO.fail(new RuntimeException("expected the first acquisition to fail")))
          server <- ZIO.acquireRelease(ZIO.attemptBlocking(new ServerSocket(port)))(socket =>
            ZIO.attemptBlocking(socket.close()).ignore,
          )
          result <- acquireFromPool(pool, port).map(channel => (channel.isOpen, server.isBound, !server.isClosed))
        } yield result
      }.map { case (channelOpen, serverBound, serverOpen) =>
        assertTrue(channelOpen, serverBound, serverOpen)
      }
    }.provide(
      NettyClientDriver.live.asInstanceOf[ZLayer[NettyConfig, Throwable, NettyClientDriver]],
      DnsResolver.default,
      ZLayer.succeed(NettyConfig.defaultWithFastShutdown),
    ) @@ withLiveClock

  private def connectionPoolFailureRecoverySpecs =
    connectionPoolFailureRecoverySpec(ConnectionPoolConfig.Fixed(3), "fixed") +
      connectionPoolFailureRecoverySpec(ConnectionPoolConfig.Dynamic(3, 10, Duration.Infinity), "dynamic")

  override def spec: Spec[Scope, Throwable] = {
    (connectionPoolFailureRecoverySpecs + connectionPoolSpec + connectionPoolIssuesSpec + sortAddressesSpec) @@ sequential @@ withLiveClock
  }

  private def sortAddressesSpec: Spec[Any, Nothing] =
    suite("sortAddresses")(
      test("empty chunk returns empty list") {
        val result = NettyConnectionPool.sortAddresses(Chunk.empty)
        assertTrue(result.isEmpty)
      },
      test("single IPv4 address returns single element list") {
        val ipv4   = InetAddress.getByName("127.0.0.1")
        val result = NettyConnectionPool.sortAddresses(Chunk(ipv4))
        assertTrue(result == List(ipv4))
      },
      test("single IPv6 address returns single element list") {
        val ipv6   = InetAddress.getByName("::1")
        val result = NettyConnectionPool.sortAddresses(Chunk(ipv6))
        assertTrue(result == List(ipv6))
      },
      test("IPv6 addresses come first per RFC 8305") {
        val ipv4 = InetAddress.getByName("127.0.0.1")
        val ipv6 = InetAddress.getByName("::1")

        val result = NettyConnectionPool.sortAddresses(Chunk(ipv4, ipv6))
        assertTrue(
          result.head.isInstanceOf[Inet6Address],
          result(1).isInstanceOf[Inet4Address],
        )
      },
      test("alternates between IPv6 and IPv4") {
        val ipv4_1 = InetAddress.getByName("127.0.0.1")
        val ipv4_2 = InetAddress.getByName("127.0.0.2")
        val ipv6_1 = InetAddress.getByName("::1")
        val ipv6_2 = InetAddress.getByName("::2")

        val result = NettyConnectionPool.sortAddresses(Chunk(ipv4_1, ipv4_2, ipv6_1, ipv6_2))
        assertTrue(
          result(0).isInstanceOf[Inet6Address],
          result(1).isInstanceOf[Inet4Address],
          result(2).isInstanceOf[Inet6Address],
          result(3).isInstanceOf[Inet4Address],
        )
      },
      test("handles more IPv6 than IPv4") {
        val ipv4   = InetAddress.getByName("127.0.0.1")
        val ipv6_1 = InetAddress.getByName("::1")
        val ipv6_2 = InetAddress.getByName("::2")
        val ipv6_3 = InetAddress.getByName("::3")

        val result = NettyConnectionPool.sortAddresses(Chunk(ipv4, ipv6_1, ipv6_2, ipv6_3))
        assertTrue(
          result.size == 4,
          result(0).isInstanceOf[Inet6Address],
          result(1).isInstanceOf[Inet4Address],
          result(2).isInstanceOf[Inet6Address],
          result(3).isInstanceOf[Inet6Address],
        )
      },
      test("handles more IPv4 than IPv6") {
        val ipv4_1 = InetAddress.getByName("127.0.0.1")
        val ipv4_2 = InetAddress.getByName("127.0.0.2")
        val ipv4_3 = InetAddress.getByName("127.0.0.3")
        val ipv6   = InetAddress.getByName("::1")

        val result = NettyConnectionPool.sortAddresses(Chunk(ipv4_1, ipv4_2, ipv4_3, ipv6))
        assertTrue(
          result.size == 4,
          result(0).isInstanceOf[Inet6Address],
          result(1).isInstanceOf[Inet4Address],
          result(2).isInstanceOf[Inet4Address],
          result(3).isInstanceOf[Inet4Address],
        )
      },
      test("only IPv4 addresses preserves order") {
        val ipv4_1 = InetAddress.getByName("127.0.0.1")
        val ipv4_2 = InetAddress.getByName("127.0.0.2")
        val ipv4_3 = InetAddress.getByName("127.0.0.3")

        val result = NettyConnectionPool.sortAddresses(Chunk(ipv4_1, ipv4_2, ipv4_3))
        assertTrue(result == List(ipv4_1, ipv4_2, ipv4_3))
      },
      test("only IPv6 addresses preserves order") {
        val ipv6_1 = InetAddress.getByName("::1")
        val ipv6_2 = InetAddress.getByName("::2")
        val ipv6_3 = InetAddress.getByName("::3")

        val result = NettyConnectionPool.sortAddresses(Chunk(ipv6_1, ipv6_2, ipv6_3))
        assertTrue(result == List(ipv6_1, ipv6_2, ipv6_3))
      },
    )

}
