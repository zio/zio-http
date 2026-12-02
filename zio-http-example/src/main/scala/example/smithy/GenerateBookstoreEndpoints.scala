//> using scala 2.13.18
//> using dep "dev.zio::zio-http-gen:3.12.0"
// Run from the repository root:
//   scala-cli run zio-http-example/src/main/scala/example/smithy/GenerateBookstoreEndpoints.scala
// Or:  sbt "zioHttpExample/runMain example.smithy.GenerateBookstoreEndpoints"

package example.smithy

import java.nio.file.Paths

import zio.http.gen.scala.CodeGen
import zio.http.gen.smithy.SmithyEndpointGen

/**
 * Generate Endpoints from a Smithy Model — Generate Source Files from a
 * `.smithy` File
 *
 * Reads `bookstore.smithy`, generates the endpoint and data type sources, and
 * writes them, formatted with the repository's scalafmt configuration, to the
 * `generated` folder next to this file. In this repository, run `sbt fmt`
 * afterwards, so the imports of the generated files follow the scalafix rules
 * of the build.
 */
object GenerateBookstoreEndpoints {

  val modelFile = Paths.get("zio-http-example/src/main/scala/example/smithy/bookstore.smithy")
  val outputDir = Paths.get("zio-http-example/src/main/scala/example/smithy/generated")

  def main(args: Array[String]): Unit =
    SmithyEndpointGen.fromFile(modelFile) match {
      case Left(error)  =>
        System.err.println(error)
        sys.exit(1)
      case Right(files) =>
        val written = CodeGen.writeFiles(
          files,
          basePath = outputDir,
          basePackage = "example.smithy.generated",
          scalafmtPath = Some(Paths.get(".scalafmt.conf")),
        )
        written.toList.map(_.toString).sorted.foreach(println)
    }
}
