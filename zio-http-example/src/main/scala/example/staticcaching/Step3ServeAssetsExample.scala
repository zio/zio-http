//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
// Run from the zio-http-example folder:  scala-cli run src/main/scala/example/staticcaching/Step3ServeAssetsExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.staticcaching.Step3ServeAssetsExample"

package example.staticcaching

import java.io.File

import zio._

import zio.http._

/**
 * Serve Static Files with Caching Headers — Serving the Assets Directory
 *
 * Serves the files of `site/assets` under the `/assets` URL path. The `site`
 * directory is resolved against the working directory, `zio-http-example`.
 */
object Step3ServeAssetsExample extends ZIOAppDefault {

  val siteDir = new File("site")

  val assets: Middleware[Any] =
    Middleware.serveDirectory(Path.empty / "assets", new File(siteDir, "assets"))

  def run = Server.serve(Routes.empty @@ assets).provide(Server.default)
}
