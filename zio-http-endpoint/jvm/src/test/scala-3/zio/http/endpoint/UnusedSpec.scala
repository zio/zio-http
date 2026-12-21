/*
 * Copyright 2026 the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package zio.http.endpoint

import zio.test.*
import zio.http.testkit.InProcessDispatcher

import zio.blocks.docs.Doc
import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, RoutePattern}
import zio.blocks.schema.Schema
import zio.http.{Body, Headers, Method, Path, Request, Status, URL, Version}

/**
 * Runtime and compile-time behavior of the [[Unused]] marker on endpoint input
 * case-class fields.
 *
 * At runtime a marked field still decodes and stores its value like any other
 * field; a handler may consume it either as the unwrapped value type `A`
 * (projected through `.value`) or as `Unused[A]`. At compile time the four
 * `(plain/marked, consumed/unconsumed)` combinations produce the diagnostics
 * documented on [[Unused]], verified through a real `dotc -Werror` compile.
 */
object UnusedSpec extends ZIOSpecDefault {

  final case class MarkedInput(userId: Int, debug: Unused[Boolean] = Unused(false)) derives Schema

  private val unusedEndpoint: Endpoint[Unit, MarkedInput, Int, String, AuthType.None.type] =
    Endpoint(
      RoutePattern(Method.POST, Path.root / "unused"),
      HttpCodec.Body[CodecKind.Request, MarkedInput](Schema[MarkedInput]),
      HttpCodec.Body[CodecKind.Response, Int](Schema[Int]),
      HttpCodec.Body[CodecKind.Response, String](Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private val partialRoute = unusedEndpoint.implement[EndpointResultHandler.Id] { (userId: Int) =>
    s"user=$userId"
  }

  private val unwrappedRoute = unusedEndpoint.implement[EndpointResultHandler.Id] { (userId: Int, debug: Boolean) =>
    s"user=$userId debug=$debug"
  }

  private val wrappedRoute = unusedEndpoint.implement[EndpointResultHandler.Id] {
    (userId: Int, debug: Unused[Boolean]) => s"user=$userId debug=${debug.value}"
  }

  private def request(input: MarkedInput): Request =
    Request(
      method = Method.POST,
      url = URL.fromPath(Path.root / "unused"),
      headers = Headers.empty,
      body = EndpointCodec.encodeRequestBody(unusedEndpoint.input, input),
      version = Version.`HTTP/1.1`,
    )

  private def warningSnippet(inputDecl: String, handlerParams: String, body: String): String =
    s"""package zio.http.endpoint.scratch

       |import zio.blocks.docs.Doc
       |import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, RoutePattern}
       |import zio.blocks.schema.Schema
       |import zio.http.{Method, Path}
       |import zio.http.endpoint.*
       |
       |object Scratch {
       |  final case class Input($inputDecl) derives Schema
       |  val ep: Endpoint[Unit, Input, Int, String, AuthType.None.type] =
       |    Endpoint(
       |      RoutePattern(Method.POST, Path.root / "warn"),
       |      HttpCodec.Body[CodecKind.Request, Input](Schema[Input]),
       |      HttpCodec.Body[CodecKind.Response, Int](Schema[Int]),
       |      HttpCodec.Body[CodecKind.Response, String](Schema[String]),
       |      AuthType.None,
       |      Doc.empty,
       |    )
       |  val route = ep.implement[EndpointResultHandler.Id] { ($handlerParams) => $body }
       |}
       |""".stripMargin

  def spec = suite("Unused")(
    test(".unused extension marks a value and exposes it through .value") {
      val marked: Unused[Boolean] = true.unused
      assertTrue(marked.value)
    },
    test("Schema[Unused[A]] delegates to the wrapped value's wire representation") {
      val encoded = new String(
        Schema[Unused[Boolean]].jsonCodec.encode(Unused(true)),
        java.nio.charset.StandardCharsets.UTF_8,
      )
      assertTrue(encoded == "true")
    },
    test("Unused[A] derives a distinct per-element TypeId and name") {
      val booleanId = Schema[Unused[Boolean]].reflect.typeId
      val intId     = Schema[Unused[Int]].reflect.typeId
      assertTrue(
        booleanId != intId,
        booleanId.name != "Unused",
        booleanId.name.contains("Boolean"),
        intId.name.contains("Int"),
        booleanId.fullName != intId.fullName,
      )
    },
    test("an unconsumed marked field still decodes and is stored in the Input value") {
      val req     = request(MarkedInput(5, Unused(true)))
      val decoded = EndpointCodec
        .decodeRequest(unusedEndpoint.input, req)
        .getOrElse(throw new RuntimeException("Expected MarkedInput to decode"))
      assertTrue(decoded.userId == 5, decoded.debug.value)
    },
    test("a partial handler may omit a marked field without affecting dispatch") {
      val response = InProcessDispatcher.dispatch(partialRoute, request(MarkedInput(5, Unused(true))))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(unusedEndpoint.output, response) == Right("user=5"),
      )
    },
    test("a handler may consume a marked field as its unwrapped value type A") {
      val response = InProcessDispatcher.dispatch(unwrappedRoute, request(MarkedInput(5, Unused(true))))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(unusedEndpoint.output, response) == Right("user=5 debug=true"),
      )
    },
    test("a handler may consume a marked field as Unused[A]") {
      val response = InProcessDispatcher.dispatch(wrappedRoute, request(MarkedInput(5, Unused(false))))
      assertTrue(
        response.status == Status.Ok,
        EndpointCodec.decodeResponse(unusedEndpoint.output, response) == Right("user=5 debug=false"),
      )
    },
    suite("compile-time warning diagnostics")(
      test("plain field, unconsumed -> warns 'field active was defined but never used'") {
        val code           = warningSnippet(
          "userId: Int, active: Boolean",
          "userId: Int",
          "s\"$$userId\"",
        )
        val (exit, output) = EndpointWarningsProof.compileScala3(code)
        assertTrue(
          exit != 0,
          output.contains("field active was defined but never used"),
          !output.contains("marked .unused"),
        )
      },
      test("plain field, consumed -> no warning and compiles cleanly under -Werror") {
        val code           = warningSnippet(
          "userId: Int, active: Boolean",
          "userId: Int, active: Boolean",
          "s\"$$userId-$$active\"",
        )
        val (exit, output) = EndpointWarningsProof.compileScala3(code)
        assertTrue(
          exit == 0,
          !output.contains("was defined but never used"),
          !output.contains("marked .unused"),
        )
      },
      test("marked field, unconsumed -> no warning and compiles cleanly under -Werror") {
        val code           = warningSnippet(
          "userId: Int, debug: Unused[Boolean] = Unused(false)",
          "userId: Int",
          "s\"$$userId\"",
        )
        val (exit, output) = EndpointWarningsProof.compileScala3(code)
        assertTrue(
          exit == 0,
          !output.contains("was defined but never used"),
          !output.contains("marked .unused"),
        )
      },
      test("marked field, consumed -> warns 'field debug was marked .unused but is referenced'") {
        val code           = warningSnippet(
          "userId: Int, debug: Unused[Boolean] = Unused(false)",
          "userId: Int, debug: Boolean",
          "s\"$$userId-$$debug\"",
        )
        val (exit, output) = EndpointWarningsProof.compileScala3(code)
        assertTrue(
          exit != 0,
          output.contains("field debug was marked .unused but is referenced"),
          !output.contains("was defined but never used"),
        )
      },
    ),
  )
}

/**
 * Drives the real `dotc` compiler out-of-process with `-Werror` against a
 * snippet, mirroring core's `FatalWarningsProof`, so the `.unused` field
 * diagnostics are proven to participate in a fatal-warnings build.
 */
private object EndpointWarningsProof {

  private def coursierRoot(): java.io.File = {
    val cp       = sys.props("java.class.path").split(java.io.File.pathSeparatorChar)
    val libEntry = cp
      .find(_.replace('\\', '/').contains("/org/scala-lang/scala-library/"))
      .getOrElse(
        throw new IllegalStateException(s"scala-library not found on java.class.path: ${cp.mkString(", ")}"),
      )
    new java.io.File(libEntry).getParentFile.getParentFile.getParentFile.getParentFile.getParentFile
  }

  private def findJar(root: java.io.File, groupPath: String, artifactPrefix: String): String = {
    val dir                                         = new java.io.File(root, groupPath)
    def search(d: java.io.File): List[java.io.File] =
      Option(d.listFiles()).toList.flatten.flatMap { f =>
        if (f.isDirectory) search(f)
        else if (
          f.getName.startsWith(artifactPrefix) && f.getName
            .endsWith(".jar") && !f.getName.contains("sources") && !f.getName.contains("javadoc")
        )
          List(f)
        else Nil
      }
    search(dir)
      .sortBy(_.getName)
      .lastOption
      .map(_.getAbsolutePath)
      .getOrElse(throw new IllegalStateException(s"Could not locate $artifactPrefix*.jar under $dir"))
  }

  def compileScala3(source: String): (Int, String) = {
    val root             = coursierRoot()
    val compilerJars     = Seq(
      findJar(root, "org/scala-lang", "scala3-compiler_3-"),
      findJar(root, "org/scala-lang", "scala3-library_3-"),
      findJar(root, "org/scala-lang", "scala-library-"),
      findJar(root, "org/scala-lang", "scala3-interfaces-"),
      findJar(root, "org/scala-lang", "tasty-core_3-"),
      findJar(root, "org/scala-lang/modules", "scala-asm-"),
      findJar(root, "org/scala-sbt", "compiler-interface-"),
    )
    val runtimeClasspath = sys.props("java.class.path").split(java.io.File.pathSeparator).toSeq.filterNot { entry =>
      val normalized = entry.replace('\\', '/')
      normalized.contains("/org/scala-lang/scala3-library_") ||
      normalized.contains("/org/scala-lang/scala-library/") ||
      normalized.contains("/org/scala-lang/scala3-interfaces/") ||
      normalized.contains("/org/scala-lang/tasty-core_") ||
      normalized.contains("/org/scala-lang/modules/scala-asm/") ||
      normalized.contains("/org/scala-sbt/compiler-interface/")
    }
    val fullClasspath    = (compilerJars ++ runtimeClasspath).distinct.mkString(java.io.File.pathSeparator)

    val workDir = java.nio.file.Files.createTempDirectory("endpoint-warnings-proof")
    val srcFile = workDir.resolve("Scratch.scala")
    val outDir  = java.nio.file.Files.createDirectory(workDir.resolve("out"))
    java.nio.file.Files.writeString(srcFile, source)

    val cmd = Seq(
      "java",
      "-cp",
      fullClasspath,
      "dotty.tools.dotc.Main",
      "-usejavacp",
      "-experimental",
      "-Werror",
      "-d",
      outDir.toString,
      srcFile.toString,
    )

    import scala.sys.process._
    val buffer = new StringBuilder
    val logger = ProcessLogger(line => buffer.append(line).append('\n'), line => buffer.append(line).append('\n'))
    val exit   = cmd.!(logger)
    (exit, buffer.toString)
  }
}
