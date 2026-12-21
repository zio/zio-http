package zio.http

import zio.blocks.schema.Schema

/**
 * Outbound HTTP proxy configuration for client drivers.
 *
 * Every client leg routes through the configured proxy (never a silent direct
 * fallback): plaintext and TLS requests alike target the proxy host/port and
 * tunnel/forward to the original origin authority. [[username]] / [[password]]
 * enable Basic proxy authentication (`Proxy-Authorization` on Loom CONNECT
 * tunnels; a JDK `Authenticator` on the JDK leg). JDK limitation: the JDK
 * disables Basic authentication for CONNECT tunnels by default
 * (`jdk.http.auth.tunneling.disabledSchemes=Basic`), so the JDK leg's
 * credentials are only sent when the JVM is launched with that scheme enabled
 * (e.g. `-Djdk.http.auth.tunneling.disabledSchemes=`); the Loom legs send them
 * preemptively without any JDK property. [[headers]] are extra headers attached
 * to Loom CONNECT requests; the JDK `HttpClient` builder has no hook for
 * arbitrary CONNECT headers, so that leg only honors credentials.
 *
 * `host` must be non-empty and `port` must be in `1..65535`; invalid values
 * fail fast with [[IllegalArgumentException]]. Header names/values are also
 * rejected when they contain CR/LF or empty/invalid names to prevent request
 * injection on the CONNECT line.
 *
 * Proxy TLS limitation (JDK and Loom legs): only plaintext HTTP proxies are
 * supported. The Loom legs open a plaintext TCP connection to the proxy and
 * send the `CONNECT` request - including any Basic `Proxy-Authorization`
 * credentials - in clear, and the JDK leg's `ProxySelector` likewise does not
 * negotiate TLS to the proxy itself. Consequently [[ProxyConfig.fromUrl]]
 * rejects `https://` proxy URLs instead of accepting them and silently
 * downgrading to cleartext. Origin TLS is unaffected: it still runs end-to-end
 * to the origin inside the tunnel (or via the JDK client's origin TLS).
 */
final case class ProxyConfig(
  host: String,
  port: Int,
  username: Option[String] = None,
  password: Option[String] = None,
  headers: Map[String, String] = Map.empty,
) {
  if (host == null || host.trim.isEmpty)
    throw new IllegalArgumentException("ProxyConfig.host must be non-empty")
  if (port < 1 || port > 65535)
    throw new IllegalArgumentException(s"ProxyConfig.port must be in 1..65535, got $port")
  headers.foreach { case (name, value) =>
    if (name == null || name.trim.isEmpty || name.exists(c => c == '\r' || c == '\n' || c == ':'))
      throw new IllegalArgumentException(s"ProxyConfig.headers contains an invalid header name: '$name'")
    if (value == null || value.exists(c => c == '\r' || c == '\n'))
      throw new IllegalArgumentException(s"ProxyConfig.headers entry '$name' contains an invalid value")
  }
}

object ProxyConfig {

  /** Convenience constructor for an unauthenticated HTTP proxy. */
  def http(host: String, port: Int): ProxyConfig = ProxyConfig(host, port)

  /**
   * Parses a plaintext proxy URL of the form
   * `http://[user[:pass]@]host[:port]`; an omitted port defaults to 8080.
   * Paths, queries and fragments are ignored. `https://` proxy URLs are
   * rejected because proxy TLS is not supported (the Loom legs would otherwise
   * send Basic credentials in clear over a plaintext connection). Invalid URLs
   * fail fast with [[IllegalArgumentException]].
   */
  def fromUrl(url: String, headers: Map[String, String] = Map.empty): ProxyConfig = {
    if (url == null || url.trim.isEmpty)
      throw new IllegalArgumentException("ProxyConfig.fromUrl requires a non-empty URL")
    val trimmed              = url.trim
    val schemeEnd            = trimmed.indexOf("://")
    val (scheme, rest)       =
      if (schemeEnd >= 0) (trimmed.substring(0, schemeEnd).toLowerCase, trimmed.substring(schemeEnd + 3))
      else ("http", trimmed)
    if (scheme != "http")
      throw new IllegalArgumentException(
        s"ProxyConfig.fromUrl supports plaintext http proxies only (https proxy TLS is not supported), got '$scheme'",
      )
    val authority            = {
      val end = rest.indexWhere(c => c == '/' || c == '?' || c == '#')
      if (end >= 0) rest.substring(0, end) else rest
    }
    if (authority.isEmpty)
      throw new IllegalArgumentException(s"ProxyConfig.fromUrl found no host in '$url'")
    val at                   = authority.lastIndexOf('@')
    val (userInfo, hostPort) =
      if (at >= 0) (Some(authority.substring(0, at)), authority.substring(at + 1))
      else (None, authority)
    if (hostPort.isEmpty)
      throw new IllegalArgumentException(s"ProxyConfig.fromUrl found no host in '$url'")
    val (host, port)         =
      if (hostPort.startsWith("[")) {
        val close    = hostPort.indexOf(']')
        if (close < 0)
          throw new IllegalArgumentException(s"ProxyConfig.fromUrl has an unterminated IPv6 host in '$url'")
        val hostPart = hostPort.substring(1, close)
        val tail     = hostPort.substring(close + 1)
        val portPart =
          if (tail.isEmpty) 8080
          else if (tail.startsWith(":")) parsePort(tail.substring(1), url)
          else throw new IllegalArgumentException(s"ProxyConfig.fromUrl has an invalid authority in '$url'")
        (hostPart, portPart)
      } else {
        val colon = hostPort.lastIndexOf(':')
        if (colon >= 0) (hostPort.substring(0, colon), parsePort(hostPort.substring(colon + 1), url))
        else (hostPort, 8080)
      }
    val (username, password) = userInfo match {
      case None       => (None, None)
      case Some(info) =>
        val colon = info.indexOf(':')
        if (colon >= 0) (Some(info.substring(0, colon)), Some(info.substring(colon + 1)))
        else (Some(info), None)
    }
    ProxyConfig(host, port, username, password, headers)
  }

  private def parsePort(raw: String, url: String): Int =
    try raw.toInt
    catch {
      case _: NumberFormatException =>
        throw new IllegalArgumentException(s"ProxyConfig.fromUrl has an invalid port in '$url'")
    }

  implicit val schema: Schema[ProxyConfig] = Schema.derived[ProxyConfig]
}
