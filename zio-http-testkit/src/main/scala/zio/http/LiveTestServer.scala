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

import java.util.concurrent.atomic.AtomicBoolean

import zio.blocks.context.Context

/**
 * A real loopback [[LoomServer]] binding for tests that need genuine socket and
 * wire behavior (HTTP/1.1 or HTTP/2 over Loom).
 *
 * The server binds an ephemeral localhost port and exposes the bound [[port]],
 * the backing [[ServerHandle]], and a synchronous [[Client]] matching the
 * connector protocol: [[PooledLoomH2Client]] for `Protocol.H2C` and the JDK
 * HTTP/1.1 leg (`JavaH2Client.h11`) for `Protocol.H1C`.
 *
 * Instances are `AutoCloseable`: `shutdown()` / `shutdownAndWait()` are
 * idempotent, close the client, and gracefully stop the server handle, so this
 * value works with `ZIO.acquireRelease` / `Scope`-based fixtures as well as
 * `withServer`.
 */
final class LiveTestServer private (
  val handle: ServerHandle,
  val client: Client,
  val connector: Connector,
  val host: String,
  val port: Int,
  closeClient: () => Unit,
) extends AutoCloseable {

  private val closed = new AtomicBoolean(false)

  /** Alias for [[handle]], useful when tests inspect the running state. */
  def serverHandle: ServerHandle = handle

  /** `http://<host>:<port>/` base URL for requests against this server. */
  def baseUrl: URL =
    URL.root.host(host).port(port).scheme(Scheme.HTTP)

  /** Builds an absolute URL for `path` against this server. */
  def url(path: String = ""): URL =
    path.split('/').filter(_.nonEmpty).foldLeft(baseUrl)(_ / _)

  /** Whether the underlying server handle is still running. */
  def isRunning: Boolean = handle.isRunning

  /** Gracefully stops the client and server; idempotent. */
  def shutdown(): Unit =
    if (closed.compareAndSet(false, true)) {
      try closeClient()
      finally handle.shutdownAndWait()
    }

  /** Alias for [[shutdown]], mirroring [[ServerHandle.shutdownAndWait]]. */
  def shutdownAndWait(): Unit = shutdown()

  override def close(): Unit = shutdown()
}

object LiveTestServer {

  /** Starts a loopback H2C server serving `routes` and `context`. */
  def serve[Ctx](routes: Routes[Ctx], context: Context[Ctx]): LiveTestServer =
    serve(Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2C()), routes, context)

  /**
   * Starts a loopback server with `protocol` serving `routes` and `context`.
   */
  def serve[Ctx](protocol: Protocol, routes: Routes[Ctx], context: Context[Ctx]): LiveTestServer =
    serve(Connector(bind = BindAddress.localhost(0), protocol = protocol), routes, context)

  /**
   * Starts a loopback server using `connector` serving `routes` and `context`.
   */
  def serve[Ctx](connector: Connector, routes: Routes[Ctx], context: Context[Ctx]): LiveTestServer = {
    val handle = LoomServer(connector).serve(routes, context)
    try {
      val (host, port)                         = tcpEndpoint(handle)
      val clientAndClose: (Client, () => Unit) = connector.protocol match {
        case _: Protocol.H1C =>
          val h1 = JavaH2Client.h11(ClientConfig())
          (h1, () => ())
        case _: Protocol.H2C =>
          val h2 = PooledLoomH2Client(ClientConfig(alpn = ClientAlpnPolicy.H2OnlyH2C))
          (h2, () => h2.close())
        case other           =>
          throw new IllegalArgumentException(s"LiveTestServer supports H1C and H2C connectors only, got $other")
      }
      val client                               = clientAndClose._1
      val closeClient                          = clientAndClose._2
      new LiveTestServer(handle, client, connector, host, port, closeClient)
    } catch {
      case failure: Throwable =>
        handle.shutdownAndWait()
        throw failure
    }
  }

  /** Starts a loopback H1C server serving `routes` and `context`. */
  def serveH1[Ctx](routes: Routes[Ctx], context: Context[Ctx]): LiveTestServer =
    serve(Protocol.H1C(), routes, context)

  /** Starts a loopback H2C server serving `routes` and `context`. */
  def serveH2C[Ctx](routes: Routes[Ctx], context: Context[Ctx]): LiveTestServer =
    serve(Protocol.H2C(), routes, context)

  /**
   * Runs `use` with a freshly started H2C server and always calls `shutdown()`
   * afterwards. Acquire/release friendly for synchronous tests.
   */
  def withServer[Ctx, A](routes: Routes[Ctx], context: Context[Ctx])(use: LiveTestServer => A): A = {
    val server = serve(routes, context)
    try use(server)
    finally server.shutdown()
  }

  /** Runs `use` with a freshly started server configured with `protocol`. */
  def withServer[Ctx, A](protocol: Protocol, routes: Routes[Ctx], context: Context[Ctx])(
    use: LiveTestServer => A,
  ): A = {
    val server = serve(protocol, routes, context)
    try use(server)
    finally server.shutdown()
  }

  private def tcpEndpoint(handle: ServerHandle): (String, Int) =
    handle.bindings.headOption match {
      case Some(BoundConnector(BoundAddress.Tcp(boundHost, port), _)) =>
        (if (boundHost == "0.0.0.0") "127.0.0.1" else boundHost, port)
      case Some(BoundConnector(other, _))                             =>
        throw new IllegalStateException(s"LiveTestServer requires a TCP binding, got $other")
      case None                                                       =>
        throw new IllegalStateException("LiveTestServer bound no connectors")
    }
}
