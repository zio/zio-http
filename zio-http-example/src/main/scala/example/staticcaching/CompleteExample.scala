//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
// Run from the zio-http-example folder:  scala-cli run src/main/scala/example/staticcaching/CompleteExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.staticcaching.CompleteExample"

package example.staticcaching

import java.io.File

import zio._

import zio.http._

/**
 * Serve Static Files with Caching Headers — the complete server
 *
 * Serves a single-page app from the `site` directory, sets `Cache-Control` by
 * path, and answers `If-None-Match` requests with 304 Not Modified when the
 * file's `ETag` still matches.
 */
object CompleteExample extends ZIOAppDefault {

  val siteDir = new File("site")

  val assets: Middleware[Any] =
    Middleware.serveDirectory(Path.empty / "assets", new File(siteDir, "assets"))

  val indexHtml: Handler[Any, Throwable, Request, Response] =
    Handler.fromFile(new File(siteDir, "index.html"))

  val pages: Routes[Any, Response] =
    Routes(
      Method.GET / trailing -> indexHtml.contramap[(Path, Request)](_._2),
    ).sandbox

  val site: Routes[Any, Response] = pages @@ assets

  val oneYear: Header.CacheControl =
    Header.CacheControl.Multiple(
      NonEmptyChunk(
        Header.CacheControl.Public,
        Header.CacheControl.MaxAge(365 * 24 * 60 * 60),
        Header.CacheControl.Immutable,
      ),
    )

  val cacheHeaders: HandlerAspect[Any, Unit] =
    Middleware.intercept { (request, response) =>
      if (!response.status.isSuccess) response
      else if (request.path.startsWith(Path.root / "assets")) response.addHeader(oneYear)
      else response.addHeader(Header.CacheControl.NoCache)
    }

  def opaqueTag(etag: Header.ETag): String = etag match {
    case Header.ETag.Strong(value) => value
    case Header.ETag.Weak(value)   => value
  }

  def matches(ifNoneMatch: Header.IfNoneMatch, etag: Header.ETag): Boolean =
    ifNoneMatch match {
      case Header.IfNoneMatch.Any         => true
      case Header.IfNoneMatch.ETags(tags) =>
        tags.exists(tag => Header.ETag.parse(tag).map(opaqueTag) == Right(opaqueTag(etag)))
    }

  val conditionalGet: HandlerAspect[Any, Unit] =
    Middleware.intercept { (request, response) =>
      val servedFile  = response.status == Status.Ok || response.status == Status.PartialContent
      val notModified =
        request.method == Method.GET && servedFile &&
          request.header(Header.IfNoneMatch).zip(response.header(Header.ETag)).exists { case (inm, etag) =>
            matches(inm, etag)
          }

      if (notModified)
        Response(status = Status.NotModified, headers = response.headers).removeHeader(Header.ContentRange)
      else response
    }

  def run = Server.serve(site @@ cacheHeaders @@ conditionalGet).provide(Server.default)
}
