addSbtPlugin("com.thesamet" % "sbt-protoc" % "1.1.0")

libraryDependencies ++= Seq(
  "com.thesamet.scalapb" %% "compilerplugin"    % "0.11.21",
  "dev.zio"              %% "sbt-zio-http-grpc" % "3.12.0",
)
