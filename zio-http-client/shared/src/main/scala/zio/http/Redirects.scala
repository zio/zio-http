package zio.http

import java.io.IOException
import java.util.Locale

import zio.blocks.chunk.Chunk

/**
 * Shared redirect-following policy used by every JVM client leg.
 *
 * Drivers wrap their single-hop exchange in [[follow]] so redirect semantics
 * live in exactly one place (the JDK client's own redirect handling is
 * disabled: `JavaH2Client` constructs it with `Redirect.NEVER`).
 *
 * Contract:
 *   - follows `301`, `302`, `303`, `307` and `308` up to
 *     `ClientConfig.maxRedirects`; exceeding the limit fails with
 *     [[IOException]] (never loops forever);
 *   - `followRedirects = false` disables following and returns the first
 *     response untouched;
 *   - `303` (and `301`/`302` for `POST`) switches to `GET`, drops the request
 *     body and removes body-specific headers (`content-length`, `content-type`,
 *     `content-encoding`, `content-md5`, `transfer-encoding`, `expect`,
 *     `trailer`, `trailers`); `HEAD` stays `HEAD`;
 *   - `307`/`308` preserve method and body, which requires a replayable body
 *     (`Body.toStream.knownChunk` defined) - otherwise the follow fails with
 *     [[IOException]] before the next request is sent;
 *   - relative and absolute `Location` values are resolved against the current
 *     request URL with the blocks `URL`/`Path`/`QueryParams` API; a missing or
 *     blank `Location` returns the response as-is, while a malformed one fails
 *     with [[IOException]];
 *   - `authorization`, `proxy-authorization` and `cookie` headers are stripped
 *     when the redirect crosses origins (scheme, host, effective port) and
 *     preserved on same-origin redirects;
 *   - every redirect response body is drained before following so streaming
 *     legs (notably [[PooledLoomH2Client]]) release their pool slot; draining
 *     stays bounded by each leg's `ClientConfig.maxResponseBodySize`.
 */
private[http] object Redirects {

  private val SensitiveHeaders: List[String] =
    List("authorization", "proxy-authorization", "cookie")

  private val DroppedBodyHeaders: List[String] =
    List(
      "content-length",
      "content-type",
      "content-encoding",
      "content-md5",
      "transfer-encoding",
      "expect",
      "trailer",
      "trailers",
    )

  /** Follows redirects for `request` using `sendOnce` as the single hop. */
  def follow(request: Request, config: ClientConfig, sendOnce: Request => Response): Response =
    if (!config.followRedirects) sendOnce(request)
    else followLoop(request, config, sendOnce)

  private def followLoop(initial: Request, config: ClientConfig, sendOnce: Request => Response): Response = {
    var current           = initial
    var redirectsFollowed = 0
    var result: Response  = null
    var finished          = false
    while (!finished) {
      val response = sendOnce(current)
      if (!isRedirectStatus(response.status.code)) {
        result = response
        finished = true
      } else {
        readLocation(response) match {
          case None      =>
            result = response
            finished = true
          case Some(loc) =>
            val nextUrl     =
              try resolveLocation(current.url, loc)
              catch {
                case failure: Throwable =>
                  drain(response)
                  throw failure
              }
            if (redirectsFollowed >= config.maxRedirects) {
              drain(response)
              throw new IOException(
                s"Exceeded ClientConfig.maxRedirects (${config.maxRedirects}) following redirect from " +
                  s"${current.url.encode} to ${nextUrl.encode}",
              )
            }
            val nextRequest =
              try buildRedirectRequest(current, nextUrl, response.status.code)
              catch {
                case failure: Throwable =>
                  drain(response)
                  throw failure
              }
            drain(response)
            current = nextRequest
            redirectsFollowed += 1
        }
      }
    }
    result
  }

  private def isRedirectStatus(code: Int): Boolean =
    code == 301 || code == 302 || code == 303 || code == 307 || code == 308

  private def readLocation(response: Response): Option[String] =
    response.headers
      .rawGet("location")
      .toOption
      .map(_.trim)
      .filter(_.nonEmpty)

  /**
   * Resolves `location` against `base` following RFC 3986 basic reference forms
   * (scheme-absolute, network-path, absolute-path, relative-path, query and
   * fragment references), including dot-segment removal.
   */
  private[http] def resolveLocation(base: URL, location: String): URL = {
    if (base.scheme.isEmpty || base.host.isEmpty)
      throw new IOException(s"Cannot resolve redirect Location '$location' against non-absolute URL ${base.encode}")

    val trimmed = location.trim
    val parsed  =
      if (trimmed.startsWith("//")) {
        val scheme = base.scheme.get
        parseLocation(s"${scheme.text}:$trimmed", location, base)
      } else parseLocation(trimmed, location, base)

    val resolved =
      if (parsed.isAbsolute) parsed
      else if (trimmed.startsWith("?"))
        base.copy(queryParams = parsed.queryParams, fragment = parsed.fragment)
      else if (trimmed.startsWith("#"))
        base.copy(fragment = parsed.fragment)
      else {
        val path =
          if (parsed.path.hasLeadingSlash) normalizePath(parsed.path)
          else mergePath(base.path, parsed.path)
        base.copy(path = path, queryParams = parsed.queryParams, fragment = parsed.fragment)
      }

    if (resolved.scheme.isEmpty || resolved.host.isEmpty)
      throw new IOException(
        s"Redirect Location '$location' does not resolve to an absolute URL with a host (base ${base.encode})",
      )
    resolved
  }

  private def parseLocation(value: String, original: String, base: URL): URL =
    URL.parse(value) match {
      case Left(error) => throw new IOException(s"Invalid redirect Location '$original' from ${base.encode}: $error")
      case Right(url)  => url
    }

  private def normalizePath(path: Path): Path = {
    val (segments, dotTrailing) = normalizeSegments(path.segments.toList)
    Path(
      Chunk.fromIterable(segments),
      hasLeadingSlash = path.hasLeadingSlash,
      trailingSlash = path.trailingSlash || dotTrailing,
    )
  }

  private def mergePath(base: Path, relative: Path): Path = {
    val baseSegments            = base.segments.toList
    val prefix                  =
      if (base.trailingSlash) baseSegments
      else if (baseSegments.isEmpty) Nil
      else baseSegments.dropRight(1)
    val (segments, dotTrailing) = normalizeSegments(prefix ++ relative.segments.toList)
    Path(
      Chunk.fromIterable(segments),
      hasLeadingSlash = true,
      trailingSlash = relative.trailingSlash || dotTrailing,
    )
  }

  private def normalizeSegments(segments: List[String]): (List[String], Boolean) = {
    val output      = scala.collection.mutable.ListBuffer.empty[String]
    var dotTrailing = false
    segments.foreach {
      case "."     =>
        dotTrailing = true
      case ".."    =>
        dotTrailing = true
        if (output.nonEmpty) output.remove(output.length - 1)
      case segment =>
        dotTrailing = false
        output += segment
    }
    (output.toList, dotTrailing)
  }

  private def buildRedirectRequest(current: Request, nextUrl: URL, statusCode: Int): Request = {
    var next = current.copy(url = nextUrl)
    if (!sameOrigin(current.url, nextUrl))
      next = SensitiveHeaders.foldLeft(next)((request, name) => request.removeHeader(name))

    statusCode match {
      case 303       =>
        if (next.method == Method.HEAD) next
        else dropBody(next.copy(method = Method.GET))
      case 301 | 302 =>
        if (next.method == Method.POST) dropBody(next.copy(method = Method.GET))
        else {
          ensureReplayableBody(next, statusCode)
          next
        }
      case 307 | 308 =>
        ensureReplayableBody(next, statusCode)
        next
      case _         =>
        next
    }
  }

  private def dropBody(request: Request): Request = {
    var next = request.copy(body = Body.empty)
    DroppedBodyHeaders.foreach(name => next = next.removeHeader(name))
    next
  }

  private def ensureReplayableBody(request: Request, statusCode: Int): Unit =
    if (request.body.toStream.knownChunk.isEmpty)
      throw new IOException(
        s"Cannot follow HTTP $statusCode redirect for ${request.method.name} ${request.url.encode}: " +
          "request body is not replayable (body stream has no knownChunk)",
      )

  private def sameOrigin(left: URL, right: URL): Boolean =
    origin(left) == origin(right)

  private def origin(url: URL): (String, String, Int) = {
    val scheme      = url.scheme.map(_.text.toLowerCase(Locale.ROOT)).getOrElse("")
    val host        = url.host.map(_.toLowerCase(Locale.ROOT)).getOrElse("")
    val defaultPort = scheme match {
      case "http"  => 80
      case "https" => 443
      case _       => -1
    }
    (scheme, host, url.port.getOrElse(defaultPort))
  }

  /**
   * Consumes a redirect response body before the next hop. Required for
   * streaming legs: a pooled body holds its connection slot until fully read,
   * and the leg's own cap bounds this drain.
   */
  private def drain(response: Response): Unit = {
    val _ = response.body.toChunk
  }
}
