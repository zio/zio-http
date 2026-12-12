addSbtPlugin("com.thesamet" % "sbt-protoc" % "1.0.8")

libraryDependencies ++= Seq(
  "com.thesamet.scalapb" %% "compilerplugin"    % "0.11.22",
  "dev.zio"              %% "sbt-zio-http-grpc" % "3.12.0",
)
