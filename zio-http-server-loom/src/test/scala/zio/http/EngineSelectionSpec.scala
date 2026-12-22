package zio.http

import zio.test._

/**
 * Built-in engine selection: H2C and H2 connectors resolve to the same
 * stateless `H2Engine` singleton (TLS vs cleartext is connector transport, not
 * version), cleartext H1C resolves to the stateless `H1Engine` singleton, while
 * H3 has a connector type but no engine and is refused before bind. No
 * user-visible engine arguments are involved.
 */

object EngineSelectionSpec extends ZIOSpecDefault {

  private def tlsHole: TlsConfig =
    TlsConfig(
      certChain = TlsSource.PemString(zio.blocks.config.Secret("CERT")),
      privateKey = TlsSource.PemString(zio.blocks.config.Secret("KEY")),
    )

  private def tlsShared: TlsConfig =
    tlsHole.copy(alpnProtocols = List("h2", "http/1.1"), alpnPolicy = AlpnPolicy.NegotiateH2Preferred)

  private def tlsH1: TlsConfig =
    tlsHole.copy(alpnProtocols = List("http/1.1"), alpnPolicy = AlpnPolicy.NegotiateH2Preferred)

  override def spec = suite("EngineSelectionSpec")(
    test("H2C and H2 connectors select the same H2 singleton") {
      val h2c = Connector(bind = BindAddress.localhost(0))
      val h2  = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H2(tlsHole))
      assertTrue(HttpEngine.engineFor(h2c) eq H2Engine, HttpEngine.engineFor(h2) eq H2Engine)
    },
    test("an H1C connector selects the H1 engine") {
      val h1c = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C())
      assertTrue(HttpEngine.engineFor(h1c) eq H1Engine)
    },
    test("an H1 TLS connector selects the H1 engine") {
      val h1 = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1(tlsH1))
      assertTrue(HttpEngine.engineFor(h1) eq H1Engine)
    },
    test("shared TLS H1+H2 connectors select the shared TLS dispatch engine") {
      val viaVariant = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H1H2(tlsShared),
        negotiation = NegotiationPolicy.TlsAlpn,
      )
      val viaH2Alpn  = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H2(tlsShared),
        negotiation = NegotiationPolicy.TlsAlpn,
      )
      assertTrue(
        HttpEngine.engineFor(viaVariant) eq H1H2TlsEngine,
        HttpEngine.engineFor(viaH2Alpn) eq H1H2TlsEngine,
      )
    },
    test("shared cleartext H1+H2C connectors select the shared cleartext dispatch engine") {
      val viaVariant = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H1H2C(),
        negotiation = NegotiationPolicy.CleartextPreface,
      )
      val viaH2C     = Connector(
        bind = BindAddress.localhost(0),
        protocol = Protocol.H2C(),
        negotiation = NegotiationPolicy.CleartextPreface,
      )
      assertTrue(
        HttpEngine.engineFor(viaVariant) eq H1H2CleartextEngine,
        HttpEngine.engineFor(viaH2C) eq H1H2CleartextEngine,
      )
    },
    test("H3 connector has no engine") {
      val h3      = Connector(bind = BindAddress.localhost(0), protocol = Protocol.H3(tlsHole))
      val outcome =
        try {
          HttpEngine.engineFor(h3)
          "resolved"
        } catch {
          case InvalidConnector(ConnectorFailure.H3NotAdvertised) => "refused"
        }
      assertTrue(outcome == "refused")
    },
  )
}
