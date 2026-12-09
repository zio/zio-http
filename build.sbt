import BuildHelper.*
import Dependencies.{scalafmt, *}
import scala.sys.process.*

import scala.concurrent.duration.*

val releaseDrafterVersion = "5"

lazy val generateApiDocs = taskKey[File]("Generate the unified Scaladoc into website/static/api")

// Setting default log level to INFO
val _ = sys.props += ("ZIOHttpLogLevel" -> Debug.ZIOHttpLogLevel)

// CI Configuration
//
// Maven Central rate-limits our CI (HTTP 429) because the Jmh matrix fans out to
// ~20 jobs that all resolve dependencies at once. Resolve through Google's Maven
// Central mirror instead, keeping Maven Central as a fallback for artifacts the
// mirror does not have.
//
// - coursier/setup-action mirrors repo1.maven.org to the Google mirror, which
//   also covers repositories hardcoded in app descriptors (the failing
//   `cs install --contrib sbt` lookup).
// - COURSIER_REPOSITORIES additionally redirects every `cs` invocation, with
//   the Apache Central host as a fallback.
// - SBT_OPTS makes sbt use .github/sbt-repositories, which lists the mirror
//   first and Maven Central (plus Sonatype snapshots) as fallbacks. Maven
//   Central is the Apache host there so the action-level mirror above cannot
//   shadow that fallback.
val ciJvmOptions           =
  "-Xms4G -Xmx8G -XX:+UseG1GC -Xss10M -XX:ReservedCodeCacheSize=1G -XX:NonProfiledCodeHeapSize=512m -Dfile.encoding=UTF-8"
val sbtRepositoriesOptions =
  "-Dsbt.override.build.repos=true -Dsbt.repository.config=.github/sbt-repositories"

ThisBuild / githubWorkflowEnv += ("JDK_JAVA_OPTIONS"      -> ciJvmOptions)
ThisBuild / githubWorkflowEnv += ("SBT_OPTS"              -> s"$ciJvmOptions $sbtRepositoriesOptions")
ThisBuild / githubWorkflowEnv += ("COURSIER_REPOSITORIES" -> s"$MavenCentralMirror|$MavenCentralFallback")

ThisBuild / resolvers += Resolver.sonatypeCentralSnapshots
ThisBuild / libraryDependencySchemes += "dev.zio" %% "zio-json" % VersionScheme.Always

ThisBuild / githubWorkflowJavaVersions   := Seq(
  JavaSpec.graalvm(Graalvm.Distribution("graalvm"), "25"),
  JavaSpec.temurin("17"),
  JavaSpec.temurin("25"),
)
ThisBuild / githubWorkflowTargetBranches := Seq("main")
ThisBuild / githubWorkflowPREventTypes   := Seq(
  PREventType.Opened,
  PREventType.Synchronize,
  PREventType.Reopened,
  PREventType.Edited,
  PREventType.Labeled,
)

ThisBuild / githubWorkflowAddedJobs :=
  Seq(
    WorkflowJob(
      id = "mima_check",
      name = "Mima Check",
      steps = List(
        WorkflowStep.Use(UseRef.Public("actions", "checkout", "v4"), Map("fetch-depth" -> "0")),
        coursierSetup,
      ) ++ WorkflowStep.SetupJava(List(JavaSpec.temurin("25"))) :+ WorkflowStep.Sbt(List("mimaChecks")),
      cond = Option("${{ github.event_name == 'pull_request' }}"),
      scalas = List(Scala213),
      javas = List(JavaSpec.temurin("25")),
    ),
  ) ++ ScoverageWorkFlow(50, 60) ++ JmhBenchmarkWorkflow(1) ++ BenchmarkWorkFlow()

// The publish job runs `ci-release`, which builds what it needs, so it does not
// need the build jobs' target directories. Passing them through artifacts only
// made the release fragile: re-running the publish job discards the previous
// attempt's artifacts, so the download then fails and the release cannot be
// retried without re-running the whole matrix.
ThisBuild / githubWorkflowArtifactUpload := false

ThisBuild / githubWorkflowTargetTags ++= Seq("v*")
ThisBuild / githubWorkflowPublishTargetBranches += RefPredicate.StartsWith(Ref.Tag("v"))
ThisBuild / githubWorkflowPublishPreamble := Seq(coursierSetup)
ThisBuild / githubWorkflowPublish         :=
  Seq(
    WorkflowStep.Sbt(
      List("ci-release"),
      name = Some("Release"),
      env = Map(
        "PGP_PASSPHRASE"    -> "${{ secrets.PGP_PASSPHRASE }}",
        "PGP_SECRET"        -> "${{ secrets.PGP_SECRET }}",
        "SONATYPE_PASSWORD" -> "${{ secrets.SONATYPE_PASSWORD }}",
        "SONATYPE_USERNAME" -> "${{ secrets.SONATYPE_USERNAME }}",
        "CI_RELEASE_MODE"   -> "1",
      ),
    ),
    WorkflowStep.Sbt(
      List("ci-release"),
      name = Some("Release Shaded"),
      env = Map(
        Shading.env.PUBLISH_SHADED -> "true",
        "PGP_PASSPHRASE"           -> "${{ secrets.PGP_PASSPHRASE }}",
        "PGP_SECRET"               -> "${{ secrets.PGP_SECRET }}",
        "SONATYPE_PASSWORD"        -> "${{ secrets.SONATYPE_PASSWORD }}",
        "SONATYPE_USERNAME"        -> "${{ secrets.SONATYPE_USERNAME }}",
        "CI_RELEASE_MODE"          -> "1",
      ),
    ),
  )
//scala fix isn't available for scala 3 so ensure we only run the fmt check
//using the latest scala 2.13
ThisBuild / githubWorkflowBuildPreamble   := Seq(
  coursierSetup,
  WorkflowStep.Run(
    name = Some("Check formatting"),
    commands = List(s"sbt ++${Scala213} fmtCheck"),
    cond = Some(s"matrix.scala == '${Scala213}'"),
  ),
)

ThisBuild / githubWorkflowBuildPostamble :=
  WorkflowJob(
    "checkDocGeneration",
    "Check doc generation",
    List(
      coursierSetup,
      WorkflowStep.Run(
        commands = List(s"sbt ++${Scala213} doc"),
        name = Some("Check doc generation"),
        cond = Some("${{ github.event_name == 'pull_request' }}"),
      ),
    ),
    scalas = List(Scala213),
  ).steps ++
    WorkflowJob(
      id = "zio-http-shaded-tests",
      name = "Test shaded version of zio-http",
      steps = List(
        WorkflowStep.Sbt(
          name = Some("zio-http-shaded Tests"),
          commands = List("zioHttpShadedTests/test"),
          cond = Some(s"matrix.scala == '$Scala213'"),
          env = Map(Shading.env.PUBLISH_SHADED -> "true"),
        ),
      ),
    ).steps :+
    WorkflowStep.Run(
      name = Some("Build the OpenAPI codegen example"),
      commands = List("cd zio-http-example-openapi-codegen && sbt compile"),
      cond = Some(s"matrix.scala == '$Scala213'"),
    )

inThisBuild(
  List(
    organization := "dev.zio",
    homepage     := Some(url("https://ziohttp.com/")),
    licenses     := List("Apache-2.0" -> url("http://www.apache.org/licenses/LICENSE-2.0")),
  ),
)

ThisBuild / githubWorkflowBuildTimeout := Some(60.minutes)

lazy val exampleProjects: Seq[ProjectReference] =
  if ("git describe --tags --exact-match".! == 0) Seq.empty[ProjectReference]
  else
    Seq[ProjectReference](
      zioHttpExampleBasicAuth,
      zioHttpExampleCookieAuth,
      zioHttpExampleDigestAuth,
      zioHttpExampleOpaqueBearerTokenAuth,
      zioHttpExampleJwtBearerTokenAuth,
      zioHttpExampleJwtBearerRefreshTokenAuth,
      zioHttpExampleOauthBearerTokenAuth,
      zioHttpExampleWebauthn,
      zioHttpExampleRestApiTutorial,
      zioHttpExampleProtobufEndpoints,
    )

lazy val aggregatedProjects: Seq[ProjectReference] =
  if (Shading.shadingEnabled) {
    Seq(
      zioHttpJVM,
      zioHttpJS,
      zioHttpTestkit,
    )
  } else {
    Seq[ProjectReference](
      zioHttpJVM,
      zioHttpJS,
      zioHttpBenchmarks,
      zioHttpCli,
      zioHttpDatastarSdk,
      zioHttpGen,
      sbtZioHttpGrpc,
      sbtZioHttpGrpcTests,
      zioHttpHtmx,
      zioHttpStomp,
      zioHttpMetrics,
      zioHttpExample,
      zioHttpExampleDatastarChat,
      zioHttpTestkit,
      zioHttpTools,
      docs,
    ) ++ exampleProjects
  }

lazy val root = (project in file("."))
  .settings(stdSettings("zio-http-root"))
  .settings(publishSetting(false))
  .aggregate(aggregatedProjects *)

lazy val zioHttp = crossProject(JSPlatform, JVMPlatform)
  .in(file("zio-http"))
  .enablePlugins(Shading.plugins() *)
  .settings(stdSettings("zio-http"))
  .settings(publishSetting(true))
  .settings(settingsWithHeaderLicense)
  .settings(meta)
  .settings(crossProjectSettings)
  .settings(Shading.shadingSettings())
  .settings(
    autoCompilerPlugins := true,
    addCompilerPlugin("com.lihaoyi" %% "unroll-plugin" % "0.2.0"),
  )
  .settings(
    libraryDependencies ++= {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((2, _)) =>
          Seq("org.scala-lang" % "scala-reflect" % scalaVersion.value)
        case _            => Seq.empty
      }
    },
  )
  .jvmSettings(
    libraryDependencies += unroll,
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    libraryDependencies ++= Seq(
      `zio`,
      `zio-streams`,
      `zio-schema`,
      `zio-schema-json`,
      `zio-schema-protobuf`,
      `zio-test`,
      `zio-test-sbt`,
      `scala-compat-collection`,
    ) ++ netty ++ {
      // The shaded artifact renames the `netty-pkitesting` classes, so it has to bundle them: sbt-shading only bundles
      // dependencies of the `compile` configuration, which excludes `Optional` ones.
      if (Shading.shadingEnabled) pkiTesting else pkiTesting.map(_ % Optional)
    },
  )
  .jvmSettings(MimaSettings.mimaSettings(failOnProblem = true))
  .jsSettings(
    ThisProject / fork := false,
    testFrameworks     := Seq(new TestFramework("zio.test.sbt.ZTestFramework")),
    libraryDependencies ++= Seq(
      "org.scala-lang.modules" %%% "scala-collection-compat" % ScalaCompatCollectionVersion,
      "io.github.cquiroz"      %%% "scala-java-time"         % "2.7.0",
      "io.github.cquiroz"      %%% "scala-java-time-tzdb"    % "2.7.0",
      "org.scala-js"           %%% "scalajs-dom"             % "2.8.1",
      "dev.zio"                %%% "zio-test"                % ZioVersion % "test",
      "dev.zio"                %%% "zio-test-sbt"            % ZioVersion % "test",
      "dev.zio"                %%% "zio"                     % ZioVersion,
      "dev.zio"                %%% "zio-streams"             % ZioVersion,
      "dev.zio"                %%% "zio-schema"              % ZioSchemaVersion,
      "dev.zio"                %%% "zio-schema-json"         % ZioSchemaVersion,
      "dev.zio"                %%% "zio-schema-protobuf"     % ZioSchemaVersion,
    ),
  )

lazy val zioHttpJS = zioHttp.js
  .settings(scalaJSUseMainModuleInitializer := true)

lazy val zioHttpJVM = zioHttp.jvm

/**
 * Special subproject to sanity test the shaded version of zio-http. Run using
 * `sbt -Dpublish.shaded zioHttpShadedTests/test`. This will trigger
 * `publishLocal` on zio-http and then run tests using the shaded artifact as a
 * dependency, instead of zio-http classes.
 */
lazy val zioHttpShadedTests = if (Shading.shadingEnabled) {
  (project in file("zio-http-shaded-tests"))
    .settings(stdSettings("zio-http-shaded-tests"))
    .settings(
      Compile / sources        := Nil,
      Test / sources           := (
        baseDirectory.value / ".." / "zio-http" / "src" / "test" / "scala" ** "*.scala" ---
          // Exclude tests of netty specific internal stuff
          baseDirectory.value / ".." / "zio-http" / "src" / "test" / "scala" ** "netty" ** "*.scala"
      ).get,
      Test / scalaSource       := (baseDirectory.value / ".." / "zio-http" / "src" / "test" / "scala"),
      Test / resourceDirectory := (baseDirectory.value / ".." / "zio-http" / "src" / "test" / "resources"),
      testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
      libraryDependencies ++= Seq(
        `zio-test-sbt`,
        `zio-test`,
        "dev.zio" %% "zio-http-shaded" % version.value,
      ),
    )
    .settings(publishSetting(false))
    .settings(Test / test := (Test / test).dependsOn(zioHttpJVM / publishLocal).value)
} else {
  (project in file(".")).settings(
    Compile / sources := Nil,
    Test / sources    := Nil,
    name              := "noop",
    publish / skip    := true,
  )
}

lazy val zioHttpBenchmarks = (project in file("zio-http-benchmarks"))
  .enablePlugins(JmhPlugin)
  .settings(stdSettings("zio-http-benchmarks"))
  .settings(publishSetting(false))
  .settings(
    libraryDependencies ++= Seq(
//      "com.softwaremill.sttp.tapir" %% "tapir-akka-http-server" % "1.1.0",
      "com.softwaremill.sttp.tapir"   %% "tapir-http4s-server" % "1.14.2",
      "com.softwaremill.sttp.tapir"   %% "tapir-json-circe"    % "1.14.2",
      "com.softwaremill.sttp.client3" %% "core"                % "3.11.0",
//      "dev.zio"                     %% "zio-interop-cats"    % "3.3.0",
      "org.slf4j"                      % "slf4j-api"           % "2.0.20",
      "org.slf4j"                      % "slf4j-simple"        % "2.0.20",
    ),
  )
  .dependsOn(zioHttpJVM)

lazy val zioHttpCli = (project in file("zio-http-cli"))
  .settings(stdSettings("zio-http-cli"))
  .settings(publishSetting(true))
  .settings(
    libraryDependencies ++= Seq(`zio-cli`),
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    libraryDependencies ++= Seq(
      `zio-test`,
      `zio-test-sbt`,
    ),
  )
  .dependsOn(zioHttpJVM)
  .dependsOn(zioHttpTestkit % Test)

lazy val zioHttpDatastarSdk = (project in file("zio-http-datastar-sdk"))
  .settings(stdSettings("zio-http-datastar-sdk"))
  .settings(publishSetting(true))
  .settings(
    libraryDependencies ++= Seq(
      `zio`,
      `zio-streams`,
      `zio-schema`,
      `zio-schema-json`,
      `zio-test`,
      `zio-test-sbt`,
    ),
  )
  .dependsOn(zioHttpJVM)

lazy val zioHttpHtmx = (project in file("zio-http-htmx"))
  .settings(
    stdSettings("zio-http-htmx"),
    publishSetting(true),
    libraryDependencies ++= Seq(
      `zio-test`,
      `zio-test-sbt`,
    ),
  )
  .dependsOn(zioHttpJVM)
  .settings(MimaSettings.mimaSettings(failOnProblem = true))

lazy val zioHttpStomp = (project in file("zio-http-stomp"))
  .settings(
    stdSettings("zio-http-stomp"),
    publishSetting(true),
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    libraryDependencies ++= Seq(
      `zio`,
      `zio-streams`,
      `zio-schema`,
      `zio-test`,
      `zio-test-sbt`,
    ),
  )
  .dependsOn(zioHttpJVM)
  .dependsOn(zioHttpTestkit % Test)
  .settings(MimaSettings.mimaSettings(failOnProblem = true))

lazy val zioHttpMetrics = (project in file("zio-http-metrics"))
  .settings(
    stdSettings("zio-http-metrics"),
    publishSetting(true),
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio-metrics-connectors"            % "2.6.0",
      "dev.zio" %% "zio-metrics-connectors-prometheus" % "2.6.0",
      `zio-test`,
      `zio-test-sbt`,
    ),
  )
  .dependsOn(zioHttpJVM)
  .settings(MimaSettings.mimaSettings(failOnProblem = true))
lazy val zioHttpExample = (project in file("zio-http-example"))
  .settings(stdSettings("zio-http-example"))
  .settings(publishSetting(false))
  .settings(runSettings(Debug.Main))
  .settings(
    libraryDependencies ++= Seq(
      `jwt-core`,
      `jwt-zio-json`,
      `zio-schema-json`,
    ),
  )
  .settings(
    run / fork := true,
    run / javaOptions ++= Seq("-Xms4G", "-Xmx4G", "-XX:+UseG1GC"),
    libraryDependencies ++= Seq(
      `zio-config`,
      `zio-config-magnolia`,
      `zio-config-typesafe`,
      "dev.zio" %% "zio-metrics-connectors"            % "2.6.0",
      "dev.zio" %% "zio-metrics-connectors-prometheus" % "2.6.0",
    ),
  )
  .dependsOn(zioHttpJVM, zioHttpCli, zioHttpGen, zioHttpDatastarSdk, zioHttpHtmx, zioHttpMetrics, zioHttpStomp)

lazy val zioHttpExampleDatastarChat = (project in file("zio-http-example-datastar-chat"))
  .disablePlugins(ScalafixPlugin)
  .settings(stdSettings("zio-http-example-datastar-chat"))
  .settings(publishSetting(false))
  .settings(
    run / fork := true,
  )
  .dependsOn(zioHttpJVM, zioHttpDatastarSdk)

lazy val zioHttpTools = (project in file("zio-http-tools"))
  .settings(stdSettings("zio-http-tools"))
  .settings(publishSetting(false))
  .settings(runSettings(Debug.Main))
  .dependsOn(zioHttpJVM)

lazy val zioHttpGen = (project in file("zio-http-gen"))
  .settings(stdSettings("zio-http-gen"))
  .settings(publishSetting(true))
  .settings(
    libraryDependencies ++= Seq(
      `zio`,
      `zio-test`,
      `zio-test-sbt`,
      `zio-config`,
      scalafmt
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-collection-compat_2.13"),
      scalametaParsers
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-collection-compat_2.13")
        .exclude("com.lihaoyi", "sourcecode_2.13"),
      `zio-json-yaml` % Test,
    ),
  )
  .settings(
    libraryDependencies ++= {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((2, n)) if n <= 12 =>
          Seq(`scala-compat-collection`)
        case _                       => Seq.empty
      }
    },
  )
  .dependsOn(zioHttpJVM)

lazy val sbtZioHttpGrpc = (project in file("sbt-zio-http-grpc"))
  .settings(stdSettings("sbt-zio-http-grpc"))
  .settings(publishSetting(true))
  .settings(
    libraryDependencies ++= Seq(
      "com.thesamet.scalapb" %% "compilerplugin"  % "0.11.21",
      "com.thesamet.scalapb" %% "scalapb-runtime" % "0.11.21" % "protobuf",
      "com.google.protobuf"   % "protobuf-java"   % "4.36.2"  % "protobuf",
    ),
  )
  .settings(
    libraryDependencies ++= {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((2, n)) if n <= 12 =>
          Seq(`scala-compat-collection`)
        case _                       => Seq.empty
      }
    },
  )
  .dependsOn(zioHttpJVM, zioHttpGen)

lazy val sbtZioHttpGrpcTests = (project in file("sbt-zio-http-grpc-tests"))
  .enablePlugins(LocalCodeGenPlugin)
  .settings(stdSettings("sbt-zio-http-grpc-tests"))
  .settings(publishSetting(false))
  .settings(
    Test / skip          := (CrossVersion.partialVersion(scalaVersion.value) != Some((2, 12))),
    ideSkipProject       := (CrossVersion.partialVersion(scalaVersion.value) != Some((2, 12))),
    libraryDependencies ++= Seq(
      `zio-test-sbt`,
      `zio-test`,
      "com.google.protobuf"   % "protobuf-java"   % "4.36.2"  % "protobuf",
      "com.thesamet.scalapb" %% "scalapb-runtime" % "0.11.21" % "protobuf",
    ),
    Compile / run / fork := true,
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    Compile / PB.targets := {
      if (CrossVersion.partialVersion(scalaVersion.value) == Some((2, 12)))
        Seq(
          scalapb.gen(grpc = false)                  -> (Compile / sourceManaged).value,
          genModule("zio.http.grpc.ZIOHttpGRPCGen$") -> (Compile / sourceManaged).value,
        )
      else Seq.empty
    },
    codeGenClasspath     := (sbtZioHttpGrpc / Compile / fullClasspath).value,
  )
  .dependsOn(zioHttpJVM, sbtZioHttpGrpc)
  .disablePlugins(ScalafixPlugin)

lazy val zioHttpTestkit = (project in file("zio-http-testkit"))
  .enablePlugins(Shading.plugins() *)
  .settings(stdSettings("zio-http-testkit"))
  .settings(publishSetting(true))
  .settings(Shading.shadingSettings())
  .settings(
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    libraryDependencies ++= netty ++ pkiTesting ++ Seq(
      `zio`,
      "dev.zio" %% "zio-test" % ZioVersion,
      `zio-test-sbt`,
    ),
  )
  .dependsOn(zioHttpJVM)

lazy val docs = project
  .in(file("zio-http-docs"))
  .settings(stdSettings("zio-http-docs"))
  .settings(publishSetting(false))
  .settings(
    excludeDependencies += "com.github.plokhotnyuk.jsoniter-scala" % "jsoniter-scala-core_2.13",
  )
  .settings(
    fork       := false,
    moduleName := "zio-http-docs",
    scalacOptions -= "-Yno-imports",
    scalacOptions -= "-Xfatal-warnings",
    scalacOptions -= "-Werror", // the Scala 3 spelling of the above
    projectName                                := "ZIO HTTP",
    mainModuleName                             := (zioHttpJVM / moduleName).value,
    projectStage                               := ProjectStage.ProductionReady,
    badgeArtifactId                            := s"${mainModuleName.value}_3",
    readmeBanner                               := {
      val logoBase = "https://raw.githubusercontent.com/zio/zio-http/main/brand/logo"
      // <picture> lets GitHub swap the lockup per theme: the wordmark is near-black ink, which
      // would be invisible on GitHub's dark canvas without the on-dark variant.
      s"""|
          |<picture>
          |  <source media="(prefers-color-scheme: dark)" srcset="$logoBase/zio-http-logo-on-dark.svg">
          |  <img alt="ZIO HTTP" src="$logoBase/zio-http-logo.svg" width="520">
          |</picture>
          |""".stripMargin
    },
    // The API reference served at /api on the website: one unified Scaladoc for every published
    // library module (the JVM side of zio-http, since JVM and JS share the public API). A new
    // published module must be added here too. The sbt-zio-http-grpc plugin is Scala 2.12 only.
    ScalaUnidoc / unidoc / unidocProjectFilter := inProjects(
      zioHttpJVM,
      zioHttpTestkit,
      zioHttpCli,
      zioHttpGen,
      zioHttpDatastarSdk,
      zioHttpHtmx,
      zioHttpStomp,
      zioHttpMetrics,
    ),
    // Scala 3 Scaladoc options: the API reference is built on Scala 3 (`sbt apiDocs`). CI's
    // "Check doc generation" runs `sbt ++2.13 doc`, which reaches this unidoc too, and Scala 2's
    // Scaladoc rejects them ("bad option: '-project'").
    ScalaUnidoc / unidoc / scalacOptions ++= {
      val root     = (ThisBuild / baseDirectory).value
      val revision = scala.util.Try("git rev-parse HEAD".!!.trim).getOrElse("main")
      if (!scalaVersion.value.startsWith("3.")) Seq.empty
      else
        Seq(
          "-project",
          "ZIO HTTP",
          "-project-version",
          version.value,
          "-sourceroot",
          root.getAbsolutePath,
          s"-source-links:github://zio/zio-http/$revision",
          "-social-links:github::https://github.com/zio/zio-http",
          // Load the side menu from one JS file: inlined, it repeats the whole package tree on every
          // page and the site grows many times larger.
          "-dynamic-side-menu",
        )
    },
    // sbt-api-mappings (via zio-sbt-website) maps every module to its javadoc.io page, so links
    // between documented types would leave the site for javadoc.io, which has no page for a
    // snapshot. Every zio-http module is documented here, so drop its mappings; other libraries
    // keep theirs.
    ScalaUnidoc / unidoc / apiMappings ~= (_.filterNot { case (_, url) =>
      url.toString.startsWith("https://javadoc.io/page/dev.zio/zio-http")
    }),
    // Copies the unified Scaladoc into website/static/api, so `yarn build` publishes it at /api.
    // The website skin (website/scripts/theme-api.mjs) targets Scaladoc 3's output, so run it on
    // Scala 3: `sbt apiDocs` (aliases.sbt) is `++3.x docs/generateApiDocs`.
    generateApiDocs                            := {
      if (!scalaVersion.value.startsWith("3."))
        sys.error(s"generateApiDocs needs Scala 3 (got ${scalaVersion.value}); run `sbt apiDocs` instead")
      val apiDir      = (ThisBuild / baseDirectory).value / "website" / "static" / "api"
      val docDir      = (ScalaUnidoc / doc).value
      IO.delete(apiDir)
      IO.copyDirectory(docDir, apiDir)
      // Scaladoc bugs in scripts/ux.js break navigation; patch them in place.
      // Each patch fails the task once its target text is gone, so a Scaladoc upgrade that fixes
      // (or rewrites) the script gets the patch reviewed instead of silently skipped.
      val uxJsPatches = Seq(
        // The dynamic side menu interpolates `baseUrl`, an array of path segments, straight into its
        // links, so JavaScript joins it with commas: under /api every menu link becomes
        // ",api/zio/http.html", which resolves against the current page and 404s. (At a site root
        // the array is [""] and the bug is invisible.) Join it with "/".
        "return `${baseUrl}/${loc.join(\"/\")}.html`;"                                   ->
          "return `${baseUrl.join(\"/\")}/${loc.join(\"/\")}.html`;",
        // Same-origin link clicks are loaded in place with jQuery's `$.get`, and jQuery comes from
        // code.jquery.com: when it fails to load, the click handler calls preventDefault and then
        // throws "$ is not defined", so no link navigates. Use fetch, and fall back to a normal page
        // load if the request fails (the never-settling promise keeps the in-place load from
        // running then).
        "$.get(href, function (data) {"                                                  ->
          ("fetch(href).then((r) => (r.ok ? r.text() : Promise.reject(r)))" +
            ".catch(() => { window.location.href = href; return new Promise(() => {}); })" +
            ".then(function (data) {"),
        // Back and Forward restore the page content but not the dynamic side menu, which keeps
        // highlighting the page you left. Update it the way a link click does.
        "  loadPageState(document, e.state);\n"                                          ->
          ("  const oldLoc = getRawLoc();\n" +
            "  loadPageState(document, e.state);\n" +
            "  if (dynamicSideMenu && updateMenu) updateMenu(oldLoc, getRawLoc());\n"),
        // A URL naming a section (#attributes) rather than a member expands it with the member's
        // toggle button, which a section does not have, so the page setup throws there and skips
        // the rest (code highlighting included). Toggle the button only when there is one.
        "btn.classList.toggle(\"expand\");\n        btn.classList.toggle(\"expanded\");" ->
          "btn?.classList.toggle(\"expand\");\n        btn?.classList.toggle(\"expanded\");",
      )
      val uxJs        = apiDir / "scripts" / "ux.js"
      val patchedUxJs = uxJsPatches.foldLeft(IO.read(uxJs)) { case (src, (broken, fixed)) =>
        if (!src.contains(broken))
          sys.error(s"$uxJs no longer contains `$broken`: check whether Scaladoc fixed it and drop this patch")
        src.replace(broken, fixed)
      }
      IO.write(uxJs, patchedUxJs)
      Keys.streams.value.log.info(s"Copied the API docs from $docDir to $apiDir")
      apiDir
    },
    ciWorkflowName                             := "Continuous Integration",
    testFrameworks += new TestFramework("zio.test.sbt.ZTestFramework"),
    libraryDependencies ++= Seq(
      `jwt-core`,
      "dev.zio" %% "zio-test" % ZioVersion,
      `zio-json-yaml`,
      `zio-config`,
      `zio-config-magnolia`,
      `zio-config-typesafe`,
      h2,
    ),
    publish / skip                             := true,
    mdocOut                                    := file("website/docs"),
    mdocVariables ++= Map(
      "ZIO_VERSION"        -> ZioVersion,
      "SCALA3_VERSION"     -> Scala3,
      "ZIO_SCHEMA_VERSION" -> ZioSchemaVersion,
      "ZIO_CONFIG_VERSION" -> ZioConfigVersion,
      "ZIO_JSON_VERSION"   -> ZioJsonVersion,
      "JWT_CORE_VERSION"   -> JwtCoreVersion,
      "H2_VERSION"         -> H2Version,
    ),
  )
  .dependsOn(zioHttpJVM, zioHttpGen, zioHttpCli, zioHttpDatastarSdk, zioHttpHtmx, zioHttpMetrics, zioHttpStomp)
  .enablePlugins(WebsitePlugin)
  .dependsOn(zioHttpTestkit)

Global / excludeLintKeys ++= Set(
  sbtZioHttpGrpcTests / autoAPIMappings,
  ideSkipProject,
)

lazy val zioHttpExampleBasicAuth =
  RootProject(file("zio-http-example-basic-auth"))

lazy val zioHttpExampleCookieAuth =
  RootProject(file("zio-http-example-cookie-auth"))

lazy val zioHttpExampleDigestAuth =
  RootProject(file("zio-http-example-digest-auth"))

lazy val zioHttpExampleOpaqueBearerTokenAuth =
  RootProject(file("zio-http-example-opaque-bearer-token-auth"))

lazy val zioHttpExampleJwtBearerTokenAuth =
  RootProject(file("zio-http-example-jwt-bearer-token-auth"))

lazy val zioHttpExampleJwtBearerRefreshTokenAuth =
  RootProject(file("zio-http-example-jwt-bearer-refresh-token-auth"))

lazy val zioHttpExampleOauthBearerTokenAuth =
  RootProject(file("zio-http-example-oauth-bearer-token-auth"))

lazy val zioHttpExampleWebauthn =
  RootProject(file("zio-http-example-webauthn"))

lazy val zioHttpExampleRestApiTutorial =
  RootProject(file("zio-http-example-rest-api-tutorial"))

lazy val zioHttpExampleProtobufEndpoints =
  RootProject(file("zio-http-example-protobuf-endpoints"))

// zio-http-example-openapi-codegen is not a RootProject of this build. Its
// project/plugins.sbt puts zio-http-gen on the sbt classpath, and inside this
// build zio-sbt-website's older zio-json would shadow the one zio-http-gen
// needs. CI builds it on its own (see githubWorkflowBuildPostamble).
