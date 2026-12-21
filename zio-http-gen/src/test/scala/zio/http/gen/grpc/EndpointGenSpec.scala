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
package zio.http.gen.grpc

import scala.io.Source

import zio.Scope
import zio.test._

import zio.http.gen.scala.CodeGen

object EndpointGenSpec extends ZIOSpecDefault {

  private def resource(path: String): String = {
    val stream = getClass.getResourceAsStream(path)
    require(stream != null, s"Missing resource $path")
    try Source.fromInputStream(stream, "UTF-8").mkString
    finally stream.close()
  }

  private def render(source: String, fileName: String = "greeter.proto"): Map[String, String] =
    EndpointGen.fromProto(source, fileName) match {
      case Right(files) => CodeGen.renderedFiles(files, "")
      case Left(error)  => throw new RuntimeException(error)
    }

  override def spec: Spec[TestEnvironment with Scope, Any] =
    suite("grpc.EndpointGen")(
      test("parses proto3 messages, nested types, maps, enums and streaming methods") {
        val parsed    = Protobuf.Parser.parse(resource("/grpc/greeter.proto"), "greeter.proto")
        val streaming = Protobuf.Parser.parse(resource("/grpc/streaming.proto"), "streaming.proto")
        assertTrue(parsed.isRight) && {
          val file      = parsed.toOption.get
          val req       = file.messages.find(_.name == "HelloRequest")
          val svc       = file.services.find(_.name == "Greeter")
          val streamSvc = streaming.toOption.flatMap(_.services.find(_.name == "ChatService"))
          assertTrue(
            file.name == "greeter",
            file.pkgPath == List("example", "greeter"),
            file.dependencies == List("google/protobuf/timestamp.proto"),
            req.isDefined,
            req.exists(_.fields.exists(f => f.name == "name" && f.fieldType == "string")),
            req.exists(_.fields.exists(f => f.name == "tags" && f.repeated)),
            req.exists(_.fields.exists(f => f.name == "nickname" && f.optional)),
            req.exists(
              _.fields.exists(f => f.name == "scores" && f.mapKey.contains("string") && f.mapValue.contains("int32")),
            ),
            req.exists(_.nestedMessages.exists(_.name == "Context")),
            req.exists(_.nestedEnums.exists(_.name == "Priority")),
            svc.isDefined,
            svc.exists(_.methods.exists(m => m.name == "SayHello" && !m.clientStreaming && !m.serverStreaming)),
            streamSvc.exists(_.methods.exists(m => m.name == "Chat" && m.clientStreaming && m.serverStreaming)),
          )
        }
      },
      test("generates v4 blocks endpoint descriptors and message source from a .proto") {
        val rendered     = render(resource("/grpc/greeter.proto"))
        val expectedKeys = Set(
          "example/greeter/HelloRequest.scala",
          "example/greeter/HelloReply.scala",
          "example/greeter/HelloRequestContext.scala",
          "example/greeter/HelloRequestPriority.scala",
          "example/greeter/Mood.scala",
          "example/greeter/Greeter.scala",
        )
        val request      = rendered.getOrElse("example/greeter/HelloRequest.scala", "")
        val reply        = rendered.getOrElse("example/greeter/HelloReply.scala", "")
        val greeter      = rendered.getOrElse("example/greeter/Greeter.scala", "")

        assertTrue(
          rendered.keySet == expectedKeys,
          request.contains("package example.greeter"),
          request.contains("case class HelloRequest("),
          request.contains("name: String"),
          request.contains("count: Int"),
          request.contains("tags: Chunk[String]"),
          request.contains("nickname: Option[String]"),
          request.contains("scores: Map[String, Int]"),
          request.contains("sent_at: Instant"),
          request.contains("context: Option[HelloRequestContext]"),
          request.contains("priority: HelloRequestPriority"),
          request.contains("implicit val schema: Schema[HelloRequest] = Schema.derived"),
          request.contains("import zio.blocks.chunk.Chunk"),
          request.contains("import java.time.Instant"),
          reply.contains("context: Option[HelloRequestContext]"),
          greeter.contains("package example.greeter"),
          greeter.contains("object Greeter"),
          greeter.contains("val SayHello ="),
          greeter.contains("""RoutePattern(Method.POST, PathCodec("Greeter/SayHello"))"""),
          greeter.contains(""".in(MediaType("application", "grpc"), Schema[HelloRequest])"""),
          greeter.contains(
            """.out(Status.fromInt(200), MediaType("application", "grpc"), Schema[HelloReply])""",
          ),
          greeter.contains("/**"),
          greeter.contains("Non-wire gRPC HTTP endpoint descriptor"),
          greeter.contains("NOT wire-compatible gRPC"),
          !greeter.contains("Chunk[HelloRequest]"),
        )
      },
      test("rejects gRPC streaming methods clearly instead of emitting fake streaming descriptors") {
        val streaming = EndpointGen.fromProto(resource("/grpc/streaming.proto"), "streaming.proto")
        val direct    =
          try {
            EndpointGen.fromProtobuf(
              Protobuf.File(
                name = "s",
                pkgPath = Nil,
                dependencies = Nil,
                services = List(
                  Protobuf.Service(
                    "Svc",
                    List(Protobuf.Method("Chat", "Req", "Resp", clientStreaming = true, serverStreaming = false)),
                  ),
                ),
              ),
            )
            None
          } catch {
            case error: IllegalArgumentException => Some(error.getMessage)
          }
        assertTrue(
          streaming.isLeft,
          streaming.swap.toOption.exists(message =>
            message.contains("ChatService.Chat") &&
              message.contains("bidirectional streaming") &&
              message.contains("non-wire") &&
              message.contains("not wire-compatible gRPC"),
          ),
          direct.exists(message =>
            message.contains("Svc.Chat") &&
              message.contains("client streaming") &&
              message.contains("non-wire"),
          ),
        )
      },
      test("supports constructing descriptors directly and preserves service file layout") {
        val descriptor = Protobuf.File(
          name = "api",
          pkgPath = Nil,
          dependencies = Nil,
          services = List(
            Protobuf.Service(
              "v1",
              List(Protobuf.Method("users", "Request", "Response", clientStreaming = false, serverStreaming = false)),
            ),
          ),
        )
        val rendered   = CodeGen.renderedFiles(EndpointGen.fromProtobuf(descriptor), "")
        val file       = rendered.getOrElse("api/V1.scala", "")
        assertTrue(
          rendered.keySet == Set("api/V1.scala"),
          file.contains("package api"),
          file.contains("object V1"),
          file.contains("""RoutePattern(Method.POST, PathCodec("v1/users"))"""),
          file.contains(""".in(MediaType("application", "grpc"), Schema[Request])"""),
          file.contains(""".out(Status.fromInt(200), MediaType("application", "grpc"), Schema[Response])"""),
        )
      },
      test("matches golden fixtures for the greeter proto") {
        val rendered = render(resource("/grpc/greeter.proto"))
        val golden   = rendered.keys.map(path => path -> resource(s"/golden/grpc/$path")).toMap
        assertTrue(
          rendered.nonEmpty,
          rendered == golden,
        )
      },
      test("is deterministic and reports malformed proto input") {
        val source   = resource("/grpc/greeter.proto")
        val first    = render(source, "greeter.proto")
        val second   = render(source, "greeter.proto")
        val badField = Protobuf.Parser.parse("syntax = \"proto3\"; message Bad { string name = ; }", "bad.proto")
        val unclosed = EndpointGen.fromProto("syntax = \"proto3\"; message Bad { string name = 1;", "bad.proto")
        assertTrue(
          first == second,
          badField.isLeft,
          unclosed.isLeft,
        )
      },
    )
}
