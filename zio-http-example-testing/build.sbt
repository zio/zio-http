ThisBuild / scalaVersion := "2.13.18"

name := "zio-http-example-testing"

libraryDependencies ++= Seq(
  "dev.zio" %% "zio"             % "2.2.0",
  "dev.zio" %% "zio-http"        % "3.11.1",
  "dev.zio" %% "zio-test"        % "2.2.0" % Test,
  "dev.zio" %% "zio-test-sbt"    % "2.2.0" % Test,
  "dev.zio" %% "zio-http-testkit" % "3.11.1"    % Test,
)

testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework")

Test / parallelExecution := false
