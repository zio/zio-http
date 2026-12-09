import sbt.*

object Dependencies {
  val JwtCoreVersion               = "11.0.4"
  val NettyVersion                 = "4.2.22.Final"
  val BouncyCastleVersion          = "1.87"
  val ScalaCompatCollectionVersion = "2.14.0"
  val ZioVersion                   = "2.1.27"
  // zio-test 2.1.27 overflows the stack when a ZTestLogger.LogEntry is printed (zio/zio#11297).
  // Keep the test libraries on 2.1.26 while the runtime is on 2.1.27.
  val ZioTestVersion               = "2.1.26"
  val ZioCliVersion                = "0.8.3"
  val ZioJsonVersion               = "1.1.3"
  val ZioSchemaVersion             = "1.9.2"
  val SttpVersion                  = "3.3.18"
  val ZioConfigVersion             = "4.1.3"
  val H2Version                    = "2.5.252"

  val `jwt-core`                = "com.github.jwt-scala"   %% "jwt-core"                % JwtCoreVersion
  val `jwt-zio-json`            = "com.github.jwt-scala"   %% "jwt-zio-json"            % JwtCoreVersion
  val h2                        = "com.h2database"          % "h2"                      % H2Version
  val `scala-compat-collection` = "org.scala-lang.modules" %% "scala-collection-compat" % ScalaCompatCollectionVersion

  val scalafmt         = "org.scalameta" %% "scalafmt-dynamic" % "3.11.5"
  val scalametaParsers = "org.scalameta" %% "parsers"          % "4.17.4"

  val netty =
    Seq(
      "io.netty" % "netty-codec-http"                % NettyVersion,
      "io.netty" % "netty-handler-proxy"             % NettyVersion,
      "io.netty" % "netty-transport-native-epoll"    % NettyVersion,
      "io.netty" % "netty-transport-native-epoll"    % NettyVersion classifier "linux-x86_64",
      "io.netty" % "netty-transport-native-epoll"    % NettyVersion classifier "linux-aarch_64",
      "io.netty" % "netty-transport-native-kqueue"   % NettyVersion,
      "io.netty" % "netty-transport-native-kqueue"   % NettyVersion classifier "osx-x86_64",
      "io.netty" % "netty-transport-native-kqueue"   % NettyVersion classifier "osx-aarch_64",
      "io.netty" % "netty-transport-native-io_uring" % NettyVersion % "provided" classifier "linux-x86_64",
      "com.aayushatharva.brotli4j" % "brotli4j" % "1.24.0" % "provided",
    )

  // Test-only Netty module (pulls in BouncyCastle), needed only by `SSLConfig.generate`.
  val `netty-pkitesting` = "io.netty" % "netty-pkitesting" % NettyVersion

  // `netty-pkitesting` with BouncyCastle raised above the vulnerable 1.84 Netty pins (CVE-2026-8763, CVE-2026-58062).
  val pkiTesting = Seq(
    `netty-pkitesting`,
    "org.bouncycastle" % "bcprov-jdk18on" % BouncyCastleVersion,
    "org.bouncycastle" % "bcpkix-jdk18on" % BouncyCastleVersion,
  )

  // Pinned to 0.2.0: 0.3.0's `unroll-plugin` is cross-published per full Scala version and has no
  // build for Scala 3.9.0.
  val unroll = "com.lihaoyi" %% "unroll-annotation" % "0.2.0"

  val zio                   = "dev.zio" %% "zio"                 % ZioVersion
  val `zio-cli`             = "dev.zio" %% "zio-cli"             % ZioCliVersion
  val `zio-config`          = "dev.zio" %% "zio-config"          % ZioConfigVersion
  val `zio-config-magnolia` = "dev.zio" %% "zio-config-magnolia" % ZioConfigVersion
  val `zio-config-typesafe` = "dev.zio" %% "zio-config-typesafe" % ZioConfigVersion
  val `zio-json-yaml`       = "dev.zio" %% "zio-json-yaml"       % ZioJsonVersion
  val `zio-streams`         = "dev.zio" %% "zio-streams"         % ZioVersion
  val `zio-schema`          = "dev.zio" %% "zio-schema"          % ZioSchemaVersion
  val `zio-schema-json`     = "dev.zio" %% "zio-schema-json"     % ZioSchemaVersion
  val `zio-schema-protobuf` = "dev.zio" %% "zio-schema-protobuf" % ZioSchemaVersion
  val `zio-schema-avro`     = "dev.zio" %% "zio-schema-avro"     % ZioSchemaVersion
  val `zio-schema-thrift`   = "dev.zio" %% "zio-schema-thrift"   % ZioSchemaVersion
  val `zio-schema-msg-pack` = "dev.zio" %% "zio-schema-msg-pack" % ZioSchemaVersion
  val `zio-test`            = "dev.zio" %% "zio-test"            % ZioTestVersion % "test"
  val `zio-test-sbt`        = "dev.zio" %% "zio-test-sbt"        % ZioTestVersion % "test"

}
