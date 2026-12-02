// The generator runs inside sbt, so its libraries go on the build's own classpath.
libraryDependencies ++= Seq(
  "dev.zio" %% "zio-http-gen"  % "3.12.0",
  "dev.zio" %% "zio-json-yaml" % "1.1.3",
)
