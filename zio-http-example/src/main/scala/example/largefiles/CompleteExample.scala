//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using file Uploads.scala
// Run from this folder:  scala-cli run CompleteExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.largefiles.CompleteExample"

package example.largefiles

import java.nio.file.Files

import zio._

import zio.stream.ZSink

import zio.http._

/**
 * Upload and Download Large Files with Streaming — Putting It Together
 *
 * One server that streams uploaded files to disk with a size limit and sends
 * them back as downloads.
 */
object CompleteExample extends ZIOAppDefault {

  val maxFileSize: Long = 100L * 1024 * 1024

  def saveFile(part: FormField.StreamingBinary): IO[Response, String] =
    for {
      name <- ZIO
        .fromOption(part.filename.flatMap(Uploads.safeName))
        .orElseFail(Response.badRequest("A file name may only contain letters, digits, dots, underscores and hyphens"))
      path = Uploads.uploadDir.resolve(name)
      written <- part.data
        .take(maxFileSize + 1)
        .run(ZSink.fromPath(path))
        .orElseFail(Response.internalServerError(s"Could not write $name"))
      _       <- ZIO.when(written > maxFileSize) {
        ZIO.attemptBlocking(Files.deleteIfExists(path)).ignore *>
          ZIO.fail(Response.error(Status.RequestEntityTooLarge, s"$name is larger than $maxFileSize bytes"))
      }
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
    Routes(
      Method.POST / "upload"                -> upload,
      Method.GET / "files" / string("name") -> download,
    )

  def run =
    ZIO.attemptBlocking(Files.createDirectories(Uploads.uploadDir)) *>
      Server.serve(routes).provide(Server.defaultWith(_.enableRequestStreaming))
}
