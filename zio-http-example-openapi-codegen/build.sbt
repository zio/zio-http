import zio.http.endpoint.openapi.OpenAPI
import zio.http.gen.openapi.EndpointGen
import zio.http.gen.scala.CodeGen
import zio.json.yaml._
import zio.schema.codec.JsonCodec

ThisBuild / scalaVersion := "2.13.18"

name := "zio-http-example-openapi-codegen"

publish / skip  := true
publishArtifact := false
run / fork      := true

libraryDependencies += "dev.zio" %% "zio-http" % "3.12.0"

Compile / sourceGenerators += Def.task {
  val spec      = (Compile / sourceDirectory).value / "openapi" / "petstore.yaml"
  val outputDir = (Compile / sourceManaged).value / "openapi"

  val openAPI = IO.read(spec).fromYaml[OpenAPI](JsonCodec.jsonDecoder(OpenAPI.schema)) match {
    case Right(api)  => api
    case Left(error) => sys.error(s"Cannot read $spec: $error")
  }

  IO.delete(outputDir)
  CodeGen
    .writeFiles(
      EndpointGen.fromOpenAPI(openAPI),
      basePath = outputDir.toPath,
      basePackage = "example.petstore.api",
      scalafmtPath = None,
    )
    .map(_.toFile)
    .toSeq
}.taskValue
