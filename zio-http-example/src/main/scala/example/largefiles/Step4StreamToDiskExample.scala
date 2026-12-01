//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file Uploads.scala
// Run from this folder:  scala-cli run Step4StreamToDiskExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.largefiles.Step4StreamToDiskExample"

package example.largefiles

import java.nio.file.Files

import zio._

import zio.stream.ZSink

import zio.http._

/**
 * Upload and Download Large Files with Streaming — Stream Each File Part to
 * Disk
 *
 * A server with request streaming turned on that writes every file part of a
 * multipart upload to the `uploads` directory as its bytes arrive.
 */
object Step4StreamToDiskExample extends ZIOAppDefault {

  def saveFile(part: FormField.StreamingBinary): IO[Response, String] =
    for {
      name    <- ZIO
        .fromOption(part.filename.flatMap(Uploads.safeName))
        .orElseFail(Response.badRequest("A file name may only contain letters, digits, dots, underscores and hyphens"))
      written <- part.data
        .run(ZSink.fromPath(Uploads.uploadDir.resolve(name)))
        .orElseFail(Response.internalServerError(s"Could not write $name"))
    } yield s"$name: $written bytes"

  val upload: Handler[Any, Response, Request, Response] =
    handler { (req: Request) =>
      for {
        form  <- req.body.asMultipartFormStream
          .orElseFail(Response.badRequest("Expected a multipart/form-data body"))
        saved <- form.fields
          .mapError(e => Response.badRequest(e.getMessage))
          .mapZIO {
            case part: FormField.StreamingBinary => saveFile(part).asSome
            case _                               => ZIO.none
          }
          .collectSome
          .runCollect
      } yield Response.text(saved.mkString("", "\n", "\n"))
    }

  val routes: Routes[Any, Response] =
    Routes(Method.POST / "upload" -> upload)

  def run =
    ZIO.attemptBlocking(Files.createDirectories(Uploads.uploadDir)) *>
      Server.serve(routes).provide(Server.defaultWith(_.enableRequestStreaming))
}
