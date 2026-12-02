ThisBuild / scalaVersion := "2.13.18"

name := "zio-http-example-protobuf-endpoints"

publish / skip  := true
publishArtifact := false
run / fork      := true

libraryDependencies ++= Seq(
  "dev.zio"              %% "zio-http"        % "3.12.0",
  "com.thesamet.scalapb" %% "scalapb-runtime" % scalapb.compiler.Version.scalapbVersion % "protobuf",
)

Compile / PB.targets := Seq(
  scalapb.gen(grpc = false)    -> (Compile / sourceManaged).value / "scalapb",
  zio.http.grpc.ZIOHttpGRPCGen -> (Compile / sourceManaged).value / "scalapb",
)
