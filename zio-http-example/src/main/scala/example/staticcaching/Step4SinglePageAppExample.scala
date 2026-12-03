//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
// Run from the zio-http-example folder:  scala-cli run src/main/scala/example/staticcaching/Step4SinglePageAppExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.staticcaching.Step4SinglePageAppExample"

package example.staticcaching

import java.io.File

import zio._

import zio.http._

/**
 * Serve Static Files with Caching Headers — Falling Back to index.html
 *
 * Serves `site/assets` under `/assets` and answers every other `GET` path with
 * `site/index.html`, so a single-page app can handle the path in the browser.
 */
object Step4SinglePageAppExample extends ZIOAppDefault {

  // Setup from the previous section: the site directory and the assets middleware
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

  def run = Server.serve(site).provide(Server.default)
}
