package zio.http

import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Pluggable blocking DNS resolver for the Loom client legs.
 *
 * The trait is purely effect-free on purpose: drivers call [[resolve]] on the
 * virtual thread performing the connection, so a resolver can be a fake in
 * tests, a caching resolver, or the platform default
 * [[ClientDnsResolver.system]]. The original hostname is always preserved for
 * SNI, certificate verification, `Host` and HTTP/2 `:authority`; only the TCP
 * connection uses the resolved addresses.
 *
 * When a [[ProxyConfig]] is configured, the resolver is used for the proxy host
 * only - the origin host is passed unchanged inside the CONNECT request and is
 * never resolved locally.
 */
trait ClientDnsResolver {

  /**
   * Resolves `host` to one or more addresses. The Loom connect seam tries them
   * in order. Throwing [[UnknownHostException]] (or any exception) fails the
   * connection attempt immediately; returning an empty list is treated as an
   * unknown host.
   */
  def resolve(host: String): List[InetAddress]
}

object ClientDnsResolver {

  /** Platform resolver backed by [[InetAddress.getAllByName]]. */
  val system: ClientDnsResolver = new ClientDnsResolver {
    override def resolve(host: String): List[InetAddress] = {
      validateHost(host)
      InetAddress.getAllByName(host).toList
    }
  }

  /**
   * Builds a resolver from a function. Null/empty results fail with
   * [[UnknownHostException]] naming the host.
   */
  def apply(lookup: String => List[InetAddress]): ClientDnsResolver = {
    if (lookup == null) throw new IllegalArgumentException("ClientDnsResolver function must not be null")
    new ClientDnsResolver {
      override def resolve(host: String): List[InetAddress] = {
        validateHost(host)
        val addresses = lookup(host)
        if (addresses == null || addresses.isEmpty) throw new UnknownHostException(host)
        addresses
      }
    }
  }

  private[http] def validateHost(host: String): Unit =
    if (host == null || host.trim.isEmpty) throw new UnknownHostException("DNS resolver requires a non-empty host")
}
