package zio.http

import java.time.Duration

import zio.blocks.schema.Schema

/**
 * Configuration for the HTTP client.
 *
 * Explicit config surfaces for drivers (notably T14's LoomH2 driver, which
 * reuses h2-codec): [[tls]] selects trust/key material and pins TLS versions,
 * [[alpn]] selects the client's ALPN offer policy, [[pool]] sizes the
 * connection pool, and [[deadline]] carries optional per-stage deadline
 * overrides. Drivers must read timeouts through [[effectiveConnectTimeout]] /
 * [[effectiveRequestTimeout]] / [[effectiveStreamTimeout]] so override
 * precedence lives in exactly one place.
 *
 * Load from an external source via:
 * {{{
 *   import zio.blocks.config.{Config, ConfigSource}
 *   val cfg: Either[_, ClientConfig] =
 *     Config.load[ClientConfig](ConfigSource.fromSystemProperties())
 * }}}
 */
final case class ClientConfig(
  connectTimeout: Duration = Duration.ofSeconds(10),
  requestTimeout: Duration = Duration.ofSeconds(30),
  followRedirects: Boolean = true,
  maxRedirects: Int = 5,
  tls: Option[ClientTlsConfig] = None,
  alpn: ClientAlpnPolicy = ClientAlpnPolicy.H2PreferredWithH11Fallback,
  pool: PoolConfig = PoolConfig(),
  deadline: DeadlineConfig = DeadlineConfig(),
  /**
   * Maximum response body size in bytes buffered per request. Bodies are
   * accounted incrementally as chunks arrive and the request fails fast past
   * the cap, so a malicious server cannot force unbounded buffering.
   */
  maxResponseBodySize: Long = ClientConfig.DefaultMaxResponseBodySize,
  /**
   * Optional outbound HTTP proxy. `None` (the default) connects directly. When
   * defined, every leg routes through this proxy (CONNECT tunnel for Loom and
   * HTTPS-JDK traffic; absolute-form forwarding for plaintext JDK HTTP/1.1) and
   * never falls back to a direct connection. Proxies are plaintext HTTP only;
   * [[ProxyConfig.fromUrl]] rejects `https://` URLs.
   */
  proxy: Option[ProxyConfig] = None,
  /**
   * Response-body decompression policy. `Disabled` (the default) preserves
   * historical behavior: no `Accept-Encoding` is added and response bodies are
   * returned untouched. `Strict`/`NonStrict` advertise `gzip` and `deflate`
   * (unless the caller set `Accept-Encoding`), decode matching
   * `Content-Encoding` response bodies with `maxDecompressedSize` enforced on
   * decompressed bytes (never above this config's [[maxResponseBodySize]]), and
   * differ on unknown encodings (`Strict` fails with `IOException`, `NonStrict`
   * passes the response through).
   */
  responseDecompression: ResponseDecompression = ResponseDecompression.Disabled,
) {
  if (maxRedirects < 0)
    throw new IllegalArgumentException(s"ClientConfig.maxRedirects must be >= 0, got $maxRedirects")
  if (maxResponseBodySize <= 0L)
    throw new IllegalArgumentException(
      s"ClientConfig.maxResponseBodySize must be positive, got $maxResponseBodySize",
    )

  /** Deadline override wins, else the legacy top-level [[connectTimeout]]. */
  def effectiveConnectTimeout: Duration =
    deadline.connectTimeout.getOrElse(connectTimeout)

  /** Deadline override wins, else the legacy top-level [[requestTimeout]]. */
  def effectiveRequestTimeout: Duration =
    deadline.requestTimeout.getOrElse(requestTimeout)

  /** Per-stream deadline; `None` (the default) means disabled. */
  def effectiveStreamTimeout: Option[Duration] =
    deadline.streamTimeout
}

object ClientConfig {

  /**
   * Default response-body cap: 16 MiB per request. Matches the one-shot H2
   * wire-client cap, so every client leg enforces the same bound by default.
   */
  val DefaultMaxResponseBodySize: Long = 16L * 1024L * 1024L

  implicit val schema: Schema[ClientConfig] = Schema.derived[ClientConfig]
}
