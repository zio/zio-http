package zio.http

import java.time.Duration

import zio.blocks.context.Context

import zio.http.h1.H1Transport
import zio.http.h2.{AcceptedConnection, H2Transport, TcpListener}

/**
 * Shared TLS dispatch engine serving H1 and H2 on one port.
 *
 * Owns a single [[TcpListener]] on a TLS connector. The listener offers exactly
 * `TlsConfig.alpnProtocols` on the wire and terminates TLS; each accepted
 * connection dispatches through [[TlsAlpnDispatch.select]]: `h2` runs on the
 * confirmed H2 serving path, `http/1.1` on the confirmed H1 serving path, and
 * unknown/empty negotiation returns at once — the handler return closes the
 * socket before any byte reaches a parser.
 *
 * No wire logic is forked: both serving paths are the same `serveAccepted`
 * methods the standalone transports use, so framing, limits, deadlines, proxy
 * trust and telemetry stay single-sourced.
 */
private[http] object H1H2TlsEngine extends HttpServerEngine {

  override def bind[Ctx](
    routes: Routes[Ctx],
    context: Context[Ctx],
    connector: Connector,
    defectHandler: DefectHandler,
  ): BoundConnectorHandle = {
    connector.validate match {
      case Left(failure) => throw InvalidConnector(failure)
      case Right(_)      => ()
    }
    val tls = connector.tlsConfig.getOrElse {
      throw InvalidConnector(ConnectorFailure.MissingTls("H1H2TlsEngine requires a TLS connector"))
    }
    connector.bind match {
      case BindAddress.Tcp(host, port) =>
        val h1       = new H1Transport(routes, context, connector, defectHandler)
        val h2       = new H2Transport(routes, context, connector, defectHandler)
        val listener = new TcpListener(host, port, Some(tls), conn => dispatch(conn, tls, h1, h2))
        val bound    = listener.start()
        BoundConnectorHandle(
          BoundConnector(BoundAddress.Tcp(bound.host, bound.port), connector.protocol),
          () => {
            try {
              h1.closeNow()
              h2.closeAll()
            } finally bound.close()
          },
          bound.isRunning,
          bound.stopAccepting,
          () => {
            h1.drain()
            h2.drainAll()
          },
          timeout => {
            val deadline  = System.nanoTime() + timeout.toNanos
            val h1Settled = h1.awaitQuiescent(timeout)
            val remaining = Duration.ofNanos(math.max(0L, deadline - System.nanoTime()))
            val h2Settled = h2.awaitQuiescent(remaining)
            h1Settled && h2Settled
          },
        )
      case BindAddress.Unix(path)      =>
        throw new UnsupportedOperationException("Unix domain sockets are not implemented yet: " + path)
    }
  }

  private def dispatch[Ctx](
    conn: AcceptedConnection,
    tls: TlsConfig,
    h1: H1Transport[Ctx],
    h2: H2Transport[Ctx],
  ): Unit =
    TlsAlpnDispatch.select(tls, conn.negotiatedAlpn) match {
      case Right(AppProtocol.H2)    => h2.serveAccepted(conn)
      case Right(AppProtocol.Http1) => h1.serveAccepted(conn)
      case _                        => () // Unknown/empty negotiation: close before any parser.
    }
}
