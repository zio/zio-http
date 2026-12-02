//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
// Run from the zio-http-example folder:  scala-cli run src/main/scala/example/staticcaching/Step5CacheControlExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.staticcaching.Step5CacheControlExample"

package example.staticcaching

import java.io.File

import zio._

import zio.http._

/**
 * Serve Static Files with Caching Headers — Setting Cache-Control by Path
 *
 * Adds a `Cache-Control` header to every successful response: assets under
 * `/assets` may be cached for a year, while `index.html` must be revalidated on
 * each use.
 */
object Step5CacheControlExample extends ZIOAppDefault {

  // Setup from the two previous sections: the assets middleware and the index.html fallback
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

  def run = Server.serve(site @@ cacheHeaders).provide(Server.default)
}
