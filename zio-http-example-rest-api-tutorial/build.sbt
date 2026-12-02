ThisBuild / scalaVersion := "2.13.18"

name := "zio-http-example-rest-api-tutorial"

publish / skip  := true
publishArtifact := false
run / fork      := true

libraryDependencies ++= Seq(
  "dev.zio"        %% "zio-http"     % "3.12.0",
  "com.h2database"  % "h2"           % "2.5.252",
  "dev.zio"        %% "zio-test"     % "2.1.26" % Test,
  "dev.zio"        %% "zio-test-sbt" % "2.1.26" % Test,
)

testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework")
