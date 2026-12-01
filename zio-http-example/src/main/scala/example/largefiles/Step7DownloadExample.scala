//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file Uploads.scala
// Run from this folder:  scala-cli run Step7DownloadExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.largefiles.Step7DownloadExample"

package example.largefiles

import zio._

import zio.http._

/**
 * Upload and Download Large Files with Streaming — Serve a File as a Download
 *
 * A server that sends a file from the `uploads` directory as a download. The
 * file is read in chunks while the response is written.
 */
object Step7DownloadExample extends ZIOAppDefault {

  val download: Handler[Any, Nothing, (String, Request), Response] =
    handler { (name: String, _: Request) =>
      Uploads.safeName(name).map(Uploads.uploadDir.resolve(_).toFile) match {
        case Some(file) if file.isFile =>
          Body.fromFile(file).map { body =>
            Response(body = body)
              .addHeader(Header.ContentType(MediaType.application.`octet-stream`))
              .addHeader(Header.ContentDisposition.attachment(file.getName))
          }
        case _                         =>
          ZIO.succeed(Response.notFound(s"No file named $name"))
      }
    }

  val routes: Routes[Any, Response] =
    Routes(Method.GET / "files" / string("name") -> download)

  def run = Server.serve(routes).provide(Server.default)
}
