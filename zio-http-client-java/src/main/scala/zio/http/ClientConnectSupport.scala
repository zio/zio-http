package zio.http

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Shared connect seam for the Loom client legs: DNS resolution, optional proxy
 * CONNECT tunneling, and deadline plumbing.
 *
 * Resolution happens here, never on the socket constructor: every address
 * returned by [[ClientDnsResolver]] is tried in order under the
 * `effectiveConnectTimeout` budget. With a [[ProxyConfig]] the resolver is used
 * for the proxy host only and a CONNECT tunnel is established to the original
 * origin authority before TLS/preface; any non-2xx or malformed proxy response
 * fails with an [[IOException]] naming the status - the caller never falls back
 * to a direct connection. Proxies are plaintext HTTP only: the proxy socket is
 * never wrapped in TLS, so CONNECT headers and Basic proxy credentials travel
 * in clear ([[ProxyConfig.fromUrl]] rejects `https://` URLs). The returned
 * socket carries the origin hostname for TLS SNI/verification at the caller's
 * existing `createSocket(raw, host, port, true)` seam.
 */
private[http] object ClientConnectSupport {

  private val MaxProxyResponseBytes = 16 * 1024
  private val StatusLine            = """^HTTP/\d+(?:\.\d+)?\s+(\d{3})(?:\s+(.*))?$""".r

  /**
   * Connects to `host:port` directly or through `config.proxy` (tunneling to
   * `host:port`). The returned socket has `SoTimeout` set to
   * `effectiveRequestTimeout`; `effectiveConnectTimeout` bounds TCP connect and
   * the proxy CONNECT handshake.
   */
  def connect(config: ClientConfig, resolver: ClientDnsResolver, host: String, port: Int): Socket =
    config.proxy match {
      case Some(proxy) =>
        val socket = openTcp(config, resolver, proxy.host, proxy.port)
        try {
          tunnel(socket, proxy, host, port, clampMillis(config.effectiveConnectTimeout.toMillis))
          socket.setSoTimeout(clampMillis(config.effectiveRequestTimeout.toMillis))
          socket
        } catch {
          case failure: Throwable =>
            closeQuietly(socket)
            throw failure
        }
      case None        =>
        val socket = openTcp(config, resolver, host, port)
        socket.setSoTimeout(clampMillis(config.effectiveRequestTimeout.toMillis))
        socket
    }

  /**
   * Resolves `host` and tries each address in order within the connect
   * deadline. A timeout on the last/only attempt is surfaced as
   * [[SocketTimeoutException]] (preserving the pooled leg's TimeoutException
   * mapping); other final failures surface as a clear [[IOException]] naming
   * the host, port and address count.
   */
  private def openTcp(config: ClientConfig, resolver: ClientDnsResolver, host: String, port: Int): Socket = {
    if (resolver == null) throw new IllegalArgumentException("ClientDnsResolver must not be null")
    val addresses       = resolver.resolve(host)
    if (addresses == null || addresses.isEmpty) throw new UnknownHostException(host)
    val timeoutMs       = clampMillis(config.effectiveConnectTimeout.toMillis)
    val deadlineNanos   = System.nanoTime() + timeoutMs.toLong * 1000000L
    var last: Throwable = null
    var index           = 0
    while (index < addresses.size) {
      val address = addresses(index)
      if (address == null) last = new UnknownHostException(s"Resolver returned a null address for $host")
      else {
        val remainingMs    = math.max(1L, (deadlineNanos - System.nanoTime()) / 1000000L)
        val attemptTimeout = math.min(timeoutMs.toLong, remainingMs).toInt
        val socket         = new Socket()
        try {
          socket.connect(new InetSocketAddress(address, port), attemptTimeout)
          return socket
        } catch {
          case failure: IOException =>
            closeQuietly(socket)
            last = failure
        }
      }
      index += 1
      if (index < addresses.size && deadlineNanos - System.nanoTime() <= 0L) index = addresses.size
    }
    last match {
      case timeout: SocketTimeoutException => throw timeout
      case null  => throw new IOException(s"Failed to connect to $host:$port: no resolved addresses")
      case cause =>
        throw new IOException(
          s"Failed to connect to $host:$port after trying ${addresses.size} resolved address(es): ${cause.getMessage}",
          cause,
        )
    }
  }

  private def tunnel(socket: Socket, proxy: ProxyConfig, originHost: String, originPort: Int, timeoutMs: Int): Unit = {
    socket.setSoTimeout(timeoutMs)
    val authority = s"$originHost:$originPort"
    val request   = new StringBuilder
    request.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
    request.append("Host: ").append(authority).append("\r\n")
    proxyAuthorization(proxy).foreach { value =>
      request.append("Proxy-Authorization: ").append(value).append("\r\n")
    }
    proxy.headers.foreach { case (name, value) =>
      request.append(name).append(": ").append(value).append("\r\n")
    }
    request.append("\r\n")
    val output    = socket.getOutputStream
    output.write(request.toString.getBytes(StandardCharsets.ISO_8859_1))
    output.flush()

    val lines     = readResponseHead(socket.getInputStream, proxy, authority)
    val firstLine = lines.headOption.getOrElse("")
    StatusLine.findFirstMatchIn(firstLine) match {
      case Some(matched) =>
        val status = matched.group(1).toInt
        if (status < 200 || status >= 300) {
          val reason = Option(matched.group(2)).filter(_.nonEmpty).map(" " + _).getOrElse("")
          throw new IOException(
            s"Proxy CONNECT to $authority failed with status $status$reason (proxy ${proxy.host}:${proxy.port})",
          )
        }
      case None          =>
        throw new IOException(
          s"Malformed proxy CONNECT response from ${proxy.host}:${proxy.port} for $authority: '$firstLine'",
        )
    }
  }

  private def proxyAuthorization(proxy: ProxyConfig): Option[String] =
    if (proxy.username.isEmpty && proxy.password.isEmpty) None
    else {
      val username = proxy.username.getOrElse("")
      val password = proxy.password.getOrElse("")
      val encoded  = Base64.getEncoder.encodeToString(s"$username:$password".getBytes(StandardCharsets.UTF_8))
      Some("Basic " + encoded)
    }

  /**
   * Reads the CONNECT response head one byte at a time so no tunneled bytes are
   * consumed past the header terminator. Bounded by [[MaxProxyResponseBytes]];
   * EOF or an over-long head fails clearly.
   */
  private def readResponseHead(input: InputStream, proxy: ProxyConfig, authority: String): List[String] = {
    val buffer            = new ByteArrayOutputStream()
    val tail              = new Array[Int](4)
    var seen              = 0
    var done              = false
    while (!done) {
      val next = input.read()
      if (next < 0)
        throw new IOException(
          s"Malformed proxy CONNECT response from ${proxy.host}:${proxy.port} for $authority: " +
            "connection closed before header terminator",
        )
      buffer.write(next)
      if (buffer.size() > MaxProxyResponseBytes)
        throw new IOException(
          s"Proxy CONNECT response from ${proxy.host}:${proxy.port} for $authority exceeds $MaxProxyResponseBytes bytes",
        )
      tail(3) = tail(2)
      tail(2) = tail(1)
      tail(1) = tail(0)
      tail(0) = next
      seen += 1
      if (seen >= 4 && tail(3) == '\r'.toInt && tail(2) == '\n'.toInt && tail(1) == '\r'.toInt && tail(0) == '\n'.toInt)
        done = true
    }
    val head              = new String(buffer.toByteArray, StandardCharsets.ISO_8859_1)
    val withoutTerminator = head.substring(0, head.length - 4)
    if (withoutTerminator.isEmpty) Nil
    else withoutTerminator.split("\r\n", -1).toList
  }

  private def clampMillis(millis: Long): Int =
    math.min(math.max(millis, 1L), Int.MaxValue.toLong).toInt

  private def closeQuietly(socket: Socket): Unit =
    if (socket != null) {
      try socket.close()
      catch { case _: Throwable => () }
    }
}
