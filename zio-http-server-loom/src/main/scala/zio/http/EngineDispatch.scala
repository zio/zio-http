package zio.http

import scala.collection.immutable.ListMap

import zio.blocks.context.Context
import zio.blocks.endpoint.{RouteTree, SegmentSubtree}
import zio.blocks.maybe.Maybe
import zio.blocks.scope.Scope
import zio.blocks.telemetry.{AttributeValue, ConsoleLogRecordProcessor, LoggerProvider, SpanKind, metric, trace}

import zio.http.h2.PeerInfo

/**
 * Protocol-neutral application semantics shared by the HTTP engines: route
 * dispatch, proxy-trust resolution, and per-request telemetry.
 *
 * Every engine constructs one instance from the same
 * `(routes, context, defectHandler, trustedProxy)` inputs and calls the same
 * methods, so handler invocation, defect mapping, forwarded-header trust
 * decisions, and telemetry stay identical across protocols.
 */
private[http] final class EngineDispatch[Ctx](
  routes: Routes[Ctx],
  context: Context[Ctx],
  defectHandler: DefectHandler,
  trustedProxy: TrustedProxyConfig,
  responseCompression: Option[ResponseCompressionConfig] = None,
  requestDecompression: RequestDecompression = RequestDecompression.Disabled,
  maxRequestBodySize: Long = Long.MaxValue,
) {

  private val routeTree: RouteTree[Route[Ctx]] = EngineDispatch.buildRouteTree(routes)

  private val requestCounter = metric.counter("http.requests.total")
  private val logger         =
    LoggerProvider.builder.addLogRecordProcessor(new ConsoleLogRecordProcessor).build().get("zio.http.EngineDispatch")

  /**
   * Connection-stable trust decision for `peer`: allowlisted CIDR match or an
   * mTLS-authenticated identity (see [[TrustedProxyConfig.isTrusted]]).
   */
  def isPeerTrusted(peer: PeerInfo): Boolean =
    trustedProxy.isTrusted(peer.address, peer.hasPeerCert)

  def decideHead(head: RequestHead): HeadDecision[Ctx] = {
    val matched = routeTree.get(head.method, head.url.path)
    if (!matched.isPresent) HeadDecision.Reject(Response.notFound, close = false)
    else {
      val route = matched.get
      route.pattern.decode(head.method, head.url.path) match {
        case Right(vars) => HeadDecision.Serve(route, vars)
        case Left(_)     => HeadDecision.Reject(Response.notFound, close = false)
      }
    }
  }

  /**
   * Runs a pre-matched decision against a fully materialised request (the
   * engine may have applied proxy resolution to it after routing).
   *
   * Request decompression runs first, protocol-neutrally: a strict unknown
   * encoding short-circuits with the helper's `415` response without invoking
   * the handler; otherwise the decoded body (still lazy, capped by
   * `min(policy.maxDecompressedSize, connector.maxRequestBodySize,
   * route.bodyLimit)` for the matched route) is dispatched. Response
   * compression wraps every response returned here — including route misses,
   * defects, and decompression rejections — under this connector's own
   * configuration only.
   */
  def dispatch(request: Request, decision: HeadDecision[Ctx]): Response = {
    val bodyLimit =
      decision match {
        case HeadDecision.Serve(route, _) =>
          math.min(maxRequestBodySize, route.bodyLimitBytes.getOrElse(Long.MaxValue))
        case HeadDecision.Reject(_, _)    =>
          maxRequestBodySize
      }
    val prepared  = prepareRequest(request, bodyLimit)
    val response  =
      prepared match {
        case response: Response      =>
          response
        case decodedRequest: Request =>
          decision match {
            case HeadDecision.Serve(route, vars)  =>
              val scope = Scope.global.open()
              try toResponse(invokeHandler(route, decodedRequest, vars, scope.scope), decodedRequest)
              finally scope.close().orThrow()
            case HeadDecision.Reject(response, _) =>
              response
          }
      }
    applyResponseCompression(request, response)
  }

  /**
   * Applies only this connector's response-compression configuration. Shared
   * with the H1 reject path, which writes a route-miss response without
   * invoking a handler.
   */
  def applyResponseCompression(request: Request, response: Response): Response =
    responseCompression match {
      case Some(config) => Compression.compressResponse(request, response, config)
      case None         => response
    }

  /**
   * Decodes the request body lazily when this connector enables request
   * decompression. The decoded body is identity-tracked back to the wire body
   * through [[BodyForwarding]] so transports still recognise an echoed body as
   * upload forwarding and stream it instead of draining the raw upload first.
   * `maxDecompressedBytes` is the effective connector/route body limit, passed
   * to the core transformer so decompressed output never exceeds the same cap
   * that bounds the wire body.
   */
  private def prepareRequest(request: Request, maxDecompressedBytes: Long): Request | Response =
    requestDecompression match {
      case RequestDecompression.Disabled => request
      case config                        =>
        Compression.decompressRequest(request, config, maxDecompressedBytes) match {
          case response: Response => response
          case decoded: Request   =>
            val tracked = BodyForwarding.track(decoded.body, request.body)
            if (tracked eq decoded.body) decoded else decoded.copy(body = tracked)
        }
    }

  /**
   * Wraps request handling in the request span, the request counter, and the
   * access-log line. Callers gate this on connector telemetry so the
   * telemetry-disabled path stays allocation-free.
   */
  def instrumentResponse(
    request: Request,
    protocolName: String,
    activeConnections: () => Long,
  )(run: => Response): Response = {
    val startedAtNanos = System.nanoTime()
    val requestPath    = request.url.path.encode

    trace.span("http.request", SpanKind.Server) { span =>
      span.setAttribute("http.request.method", request.method.toString)
      span.setAttribute("url.path", requestPath)
      span.setAttribute("network.protocol.name", protocolName)

      val response   = run
      val durationMs = nanosToMillis(System.nanoTime() - startedAtNanos)

      span.setAttribute("http.response.status_code", response.status.code.toLong)
      span.setAttribute("http.server.active_connections", activeConnections())
      span.setAttribute("http.server.duration_ms", durationMs)
      requestCounter.add(
        1L,
        "method"      -> request.method.toString,
        "path"        -> requestPath,
        "status"      -> response.status.code,
        "protocol"    -> protocolName,
      )
      logger.info(
        "HTTP request",
        "method"      -> AttributeValue.StringValue(request.method.toString),
        "path"        -> AttributeValue.StringValue(requestPath),
        "status"      -> AttributeValue.LongValue(response.status.code.toLong),
        "duration_ms" -> AttributeValue.LongValue(durationMs),
      )

      response
    }
  }

  /**
   * Gates forwarding headers on proxy trust (default-deny).
   *
   * When `peer` is trusted, `X-Forwarded-For/Proto/Host` (or RFC 7239
   * `Forwarded`) resolve the client IP, scheme, and host; otherwise the headers
   * are ignored entirely and the socket peer address is the client IP. Either
   * way the raw forwarding headers are stripped before route handlers run (an
   * attacker must not smuggle them through, nor spoof the normalized
   * `x-client-ip` / `x-peer-address` headers, which are removed from the wire
   * set and re-added here), and the peer address plus the resolved client IP
   * are attached as `x-peer-address` / `x-client-ip`.
   */
  def resolveProxy(headers: Headers, peer: PeerInfo, peerTrusted: Boolean): EngineDispatch.ResolvedProxy = {
    val trusted   = peerTrusted
    val forwarded = if (trusted) EngineDispatch.parseForwarded(headers) else None
    val clientIp  = forwarded.flatMap(_.clientIp).getOrElse(peer.address)
    // Pre-check before stripping: the common default-deny case (no
    // forwarding headers on the wire) keeps `headers` untouched and allocates
    // nothing; otherwise one single-pass rebuild, not one copy per name.
    val stripped  =
      if (EngineDispatch.hasProxyHeader(headers)) EngineDispatch.stripProxyHeaders(headers)
      else headers
    val enriched  = stripped
      .add(TrustedProxyConfig.PeerAddressHeader, peer.address)
      .add(TrustedProxyConfig.ClientIpHeader, clientIp)
    val withHost  = forwarded.flatMap(_.host) match {
      case Some(host) => enriched.set(Header.Host.name, host)
      case None       => enriched
    }
    EngineDispatch.ResolvedProxy(withHost, forwarded.flatMap(_.proto), forwarded.flatMap(_.host))
  }

  def applyProxyUrl(url: URL, proxy: EngineDispatch.ResolvedProxy): URL = {
    val withScheme = proxy.proto match {
      case Some(proto) => url.scheme(Scheme.fromString(proto))
      case None        => url
    }
    proxy.host match {
      case Some(host) =>
        Header.Host.parse(host) match {
          case parsed: Header.Host =>
            val withHost = withScheme.host(parsed.host)
            val port     = parsed.port
            if (port.isPresent) withHost.port(port.get) else withHost
          case _                   => withScheme.host(host)
        }
      case None       => withScheme
    }
  }

  private def invokeHandler(route: Route[Ctx], request: Request, vars: Any, scope: Scope): Any =
    try route.handler.handle(request, context, vars, scope)
    catch {
      // A live body's read failure is an engine-level outcome (413/400, or a
      // dead connection), not a handler defect: the engine maps it itself. It
      // must not be swallowed into a 500 response. Streaming transformers may
      // surface the public failure as the cause of a stream wrapper, so unwrap.
      case throwable: Throwable =>
        val bodyFailure = EngineDispatch.bodyFailure(throwable)
        if (bodyFailure ne null) throw bodyFailure
        else
          try defectHandler.handleDefect(request, throwable)
          catch {
            case _: Throwable => Response.internalServerError
          }
    }

  private def toResponse(result: Any, request: Request): Response =
    result match {
      case response: Response       => response
      case halt: Halt               => halt.response
      case Left(response: Response) => response
      case Right(halt: Halt)        => halt.response
      case other                    =>
        try {
          toResponse(
            defectHandler.handleDefect(request, new IllegalStateException("Unexpected handler result: " + other)),
            request,
          )
        } catch {
          case _: Throwable => Response.internalServerError
        }
    }

  private def nanosToMillis(nanos: Long): Long = nanos / 1000000L
}

private[http] object EngineDispatch {

  /**
   * Finds a public [[RequestBodyException]] on the throwable's cause chain, or
   * returns `null` when the failure is not a request-body failure. Used by the
   * transports to map errors raised while a lazily transformed body is pulled
   * (gzip/deflate decompression, response compression) to the same transport
   * outcome as a direct cursor failure.
   */
  private[http] def bodyFailure(error: Throwable): RequestBodyException = {
    var current = error
    while (current != null) {
      current match {
        case failure: RequestBodyException => return failure
        case _                             => current = current.getCause
      }
    }
    null
  }

  private[http] def buildRouteTree[Ctx](routes: Routes[Ctx]): RouteTree[Route[Ctx]] =
    routes.routes.foldLeft(RouteTree.empty[Route[Ctx]]) { (tree, route) =>
      val alternatives = route.pattern.alternatives
      if (alternatives.nonEmpty) tree.add(route.pattern, route)
      else tree.merge(rootRouteTree(route))
    }

  private[http] def rootRouteTree[Ctx](route: Route[Ctx]): RouteTree[Route[Ctx]] = {
    val rootSubtree = SegmentSubtree[Route[Ctx]](Map.empty, ListMap.empty, Maybe.present(route))
    RouteTree(Map(route.pattern.method -> rootSubtree))
  }

  /**
   * Forwarding headers stripped before route handlers run. Includes the
   * normalized `x-client-ip` / `x-peer-address` headers themselves so a peer
   * cannot spoof them: they are removed from the wire set and re-added by
   * `resolveProxy` after trust gating.
   */
  private[http] val ProxyHeaderNames: List[String] =
    List("x-forwarded-for", "x-forwarded-proto", "x-forwarded-host", "forwarded", "x-client-ip", "x-peer-address")

  private[http] final case class ForwardedValues(
    clientIp: Option[String],
    proto: Option[String],
    host: Option[String],
  )

  private[http] final case class ResolvedProxy(
    headers: Headers,
    proto: Option[String],
    host: Option[String],
  )

  /**
   * Extracts forwarding values from `X-Forwarded-For/Proto/Host`, falling back
   * to RFC 7239 `Forwarded` when no `X-Forwarded-For` is present. Only the
   * first (leftmost, closest-to-client) element is used. Returns `None` when
   * neither header family is present.
   */
  private[http] def parseForwarded(headers: Headers): Option[ForwardedValues] = {
    val xff = headers.rawGet("x-forwarded-for").toOption.map(firstListValue).filter(_.nonEmpty)
    if (xff.isDefined)
      Some(
        ForwardedValues(
          clientIp = xff.map(normalizeForwardedIp),
          proto =
            headers.rawGet("x-forwarded-proto").toOption.map(firstListValue).filter(_.nonEmpty).map(_.toLowerCase),
          host = headers.rawGet("x-forwarded-host").toOption.map(firstListValue).filter(_.nonEmpty),
        ),
      )
    else headers.rawGet("forwarded").toOption.map(parseRfc7239Forwarded)
  }

  private[http] def firstListValue(value: String): String = {
    val comma = value.indexOf(',')
    (if (comma < 0) value else value.substring(0, comma)).trim
  }

  /**
   * Normalizes one `for=` / `X-Forwarded-For` element to a bare IP: strips
   * quotes, IPv6 brackets (with optional port), and an IPv4 port suffix.
   */
  private[http] def normalizeForwardedIp(value: String): String = {
    val trimmed = value.trim.stripPrefix("\"").stripSuffix("\"").trim
    if (trimmed.startsWith("[")) {
      val close = trimmed.indexOf(']')
      if (close > 0) trimmed.substring(1, close) else trimmed
    } else {
      val colon = trimmed.indexOf(':')
      if (colon >= 0 && trimmed.indexOf(':', colon + 1) < 0 && trimmed.contains(".")) trimmed.substring(0, colon)
      else trimmed
    }
  }

  /**
   * Parses the first element of an RFC 7239 `Forwarded` header
   * (`for=…;proto=…;host=…`). Obfuscated (`_…`) and `unknown` identifiers
   * resolve to no client IP. Scanned with `indexOf` loops — no regex `split`
   * anywhere on this path.
   */
  private[http] def parseRfc7239Forwarded(value: String): ForwardedValues = {
    var clientIp: Option[String] = None
    var proto: Option[String]    = None
    var host: Option[String]     = None
    // First element only: up to the first ',' (or the end), mirroring the old
    // `split(",", 2)(0)`.
    val comma                    = value.indexOf(',')
    val end                      = if (comma < 0) value.length else comma
    var start                    = 0
    while (start < end) {
      val semi    = value.indexOf(';', start)
      val pairEnd = if (semi < 0 || semi > end) end else semi
      val eq      = value.indexOf('=', start)
      if (eq > start && eq < pairEnd) {
        val key = value.substring(start, eq).trim.toLowerCase
        val raw = value.substring(eq + 1, pairEnd).trim.stripPrefix("\"").stripSuffix("\"").trim
        key match {
          case "for"   =>
            if (raw.nonEmpty && !raw.equalsIgnoreCase("unknown") && !raw.startsWith("_"))
              clientIp = Some(normalizeForwardedIp(raw))
          case "proto" => if (raw.nonEmpty) proto = Some(raw.toLowerCase)
          case "host"  => if (raw.nonEmpty) host = Some(raw)
          case _       => ()
        }
      }
      start = pairEnd + 1
    }
    ForwardedValues(clientIp, proto, host)
  }

  /**
   * True when any forwarding/normalized header is present. Allocation-free
   * boolean scans, so the common default-deny case (nothing present) pays no
   * rebuild before `resolveProxy` keeps the headers untouched.
   */
  private[http] def hasProxyHeader(headers: Headers): Boolean =
    headers.has("x-forwarded-for") ||
      headers.has("x-forwarded-proto") ||
      headers.has("x-forwarded-host") ||
      headers.has("forwarded") ||
      headers.has("x-client-ip") ||
      headers.has("x-peer-address")

  /**
   * Strips every forwarding/normalized header in a single pass over the header
   * list (one builder, one output), replacing N per-name `remove` copies.
   * `Headers` stores names pre-lowercased, so plain equality against the
   * lowercase `ProxyHeaderNames` matches `remove`'s case-insensitive behavior.
   */
  private[http] def stripProxyHeaders(headers: Headers): Headers = {
    val pairs   = headers.toList
    val builder = HeadersBuilder.make(pairs.length)
    var index   = 0
    while (index < pairs.length) {
      val (name, value) = pairs(index)
      if (!ProxyHeaderNames.contains(name)) builder.add(name, value)
      index += 1
    }
    builder.build()
  }
}
