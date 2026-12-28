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

import zio.http.{Method, Status}

import zio.http.gen.openapi.Config.NormalizeFields
import zio.http.gen.scala.Code
import zio.http.gen.scala.Code._
import zio.http.gen.scala.CodeGen

/**
 * Generates **non-wire** v4 HTTP endpoint descriptors from protobuf service
 * definitions.
 *
 * The generated Scala values are ordinary zio-http endpoints using
 * `POST /<Service>/<Method>` with `application/grpc` media types and JSON
 * bodies. They are NOT wire-compatible gRPC: there is no protobuf binary
 * encoding, no gRPC message framing (`5-byte` length-prefixed messages), no
 * HTTP/2 stream multiplexing, no `grpc-status`/`grpc-message` trailers, no
 * deadlines or metadata handling, and no streaming RPC support.
 *
 * Unary methods are generated as descriptors with an explicit non-wire notice
 * on each endpoint. Streaming methods (`client_streaming` or
 * `server_streaming`) are rejected with a descriptive error instead of being
 * silently modeled as `Chunk[T]` JSON payloads.
 */
object EndpointGen {

  /**
   * Doc comment attached to every generated non-wire gRPC endpoint descriptor.
   */
  val NonWireDescriptorDoc: String =
    "Non-wire gRPC HTTP endpoint descriptor: JSON bodies over application/grpc, " +
      "NOT wire-compatible gRPC (no protobuf binary framing, HTTP/2 stream semantics, " +
      "grpc-status/grpc-message trailers, deadlines, metadata, or streaming)."

  private val DataImports = List(
    Code.Import("zio.blocks.schema.*"),
  )

  private val ProtoFieldNames = NormalizeFields(
    enableAutomatic = false,
    manualOverrides = Map.empty,
  )

  /**
   * Parses a .proto source string and generates non-wire v4 endpoint descriptor
   * source files. Streaming RPCs are rejected with `Left(message)`.
   */
  def fromProto(source: String, fileName: String = "service.proto"): Either[String, Code.Files] =
    Protobuf.Parser.parse(source, fileName).flatMap { file =>
      validateNoStreaming(file).map(_ => fromProtobuf(file))
    }

  /** Renders generated descriptor files keyed by relative path. */
  def generateString(protobuf: Protobuf.File, basePackage: String = ""): Map[String, String] =
    CodeGen.renderedFiles(fromProtobuf(protobuf), basePackage)

  /**
   * Generates non-wire endpoint descriptors. Throws an
   * [[IllegalArgumentException]] when the file declares a streaming RPC.
   */
  def fromProtobuf(protobuf: Protobuf.File): Code.Files = {
    validateNoStreaming(protobuf) match {
      case Left(message) => throw new IllegalArgumentException(message)
      case Right(_)      => ()
    }

    val effectivePkg: List[String] =
      if (protobuf.pkgPath.nonEmpty) protobuf.pkgPath
      else if (protobuf.name.nonEmpty) List(protobuf.name)
      else Nil

    val pkgPrefix = if (protobuf.pkgPath.nonEmpty) protobuf.pkgPath.mkString(".") + "." else ""

    val flatMessages = flattenMessages(Nil, protobuf.messages)
    val flatEnums    = flattenEnums(Nil, protobuf.enums) ++ collectNestedEnums(Nil, protobuf.messages)

    val messageScalaNames = flatMessages.map(m => scalaTypeName(m.path)).toSet
    val enumScalaNames    = flatEnums.map(e => scalaTypeName(e.path)).toSet

    val lookup: Map[String, String] = {
      val entries = flatMessages.map(m => (m.rawPath, scalaTypeName(m.path))) ++
        flatEnums.map(e => (e.rawPath, scalaTypeName(e.path)))
      val simple  = entries.groupBy(_._1.split('.').last).collect { case (k, v :: Nil) => k -> v._2 }
      entries.toMap ++ simple
    }

    def resolveName(raw: String): String = {
      val stripped   = raw.stripPrefix(".")
      val withoutPkg =
        if (pkgPrefix.nonEmpty && stripped.startsWith(pkgPrefix)) stripped.drop(pkgPrefix.length) else stripped
      lookup
        .get(withoutPkg)
        .orElse(lookup.get(stripped))
        .orElse(lookup.get(withoutPkg.split('.').last))
        .getOrElse(scalaTypeName(withoutPkg.split("[.]").toList))
    }

    def scalarType(typeName: String): Option[Code.ScalaType] = {
      val normalized = typeName.stripPrefix(".")
      val shortName  = normalized.split('.').lastOption.getOrElse(normalized)
      normalized match {
        case "double"                                               => Some(Code.Primitive.ScalaDouble)
        case "float"                                                => Some(Code.Primitive.ScalaFloat)
        case "int32" | "sint32" | "sfixed32" | "uint32" | "fixed32" =>
          Some(Code.Primitive.ScalaInt)
        case "int64" | "sint64" | "sfixed64" | "uint64" | "fixed64" =>
          Some(Code.Primitive.ScalaLong)
        case "bool"                                                 => Some(Code.Primitive.ScalaBoolean)
        case "string"                                               => Some(Code.Primitive.ScalaString)
        case "bytes"                                                =>
          Some(Code.Collection.Seq(Code.Primitive.ScalaByte, false))
        case "google.protobuf.Timestamp" | "Timestamp"              => Some(Code.Primitive.ScalaInstant)
        case "google.protobuf.Duration" | "Duration"                => Some(Code.Primitive.ScalaDuration)
        case "google.protobuf.Empty" | "Empty"                      => Some(Code.ScalaType.Unit)
        case "google.protobuf.Struct" | "Struct" | "google.protobuf.Value" | "Value" | "google.protobuf.Any" | "Any" =>
          Some(Code.ScalaType.JsonAST)
        case _ if shortName == "Timestamp" => Some(Code.Primitive.ScalaInstant)
        case _ if shortName == "Duration"  => Some(Code.Primitive.ScalaDuration)
        case _                             => None
      }
    }

    def baseType(rawType: String): Code.ScalaType =
      scalarType(rawType).getOrElse(Code.TypeRef(resolveName(rawType)))

    def mapKeyType(rawType: String): Code.ScalaType =
      scalarType(rawType).getOrElse(Code.Primitive.ScalaString)

    def fieldType(field: Protobuf.Field): Code.ScalaType = {
      (field.mapKey, field.mapValue) match {
        case (Some(k), Some(v)) =>
          Code.Collection.Map(baseType(v), Some(mapKeyType(k)))
        case _                  =>
          val base = baseType(field.fieldType)
          if (field.repeated) base.seq(nonEmpty = false)
          else {
            val isMessage = messageScalaNames.contains(resolveName(field.fieldType)) ||
              (scalarType(field.fieldType).isEmpty && !enumScalaNames.contains(resolveName(field.fieldType)))
            if (field.optional || isMessage) base.opt else base
          }
      }
    }

    val messageFiles: List[Code.File] = flatMessages.map { message =>
      val scalaName = scalaTypeName(message.path)
      val fields    = message.fields.map { field =>
        Code.Field(field.name, fieldType(field), ProtoFieldNames)
      }
      Code.File(
        path = effectivePkg :+ s"$scalaName.scala",
        pkgPath = effectivePkg,
        imports = DataImports,
        objects = Nil,
        caseClasses = List(
          Code.CaseClass(
            name = scalaName,
            fields = fields,
            companionObject = Some(Code.Object.schemaCompanion(scalaName)),
            mixins = Nil,
          ),
        ),
        enums = Nil,
      )
    }

    val enumFiles: List[Code.File] = flatEnums.map { enumDef =>
      val scalaName = scalaTypeName(enumDef.path)
      val cases     = enumDef.values.map { case (valueName, _) =>
        Code.CaseClass(scalaTypeName(List(valueName)), Nil, None, List(scalaName))
      }
      Code.File(
        path = effectivePkg :+ s"$scalaName.scala",
        pkgPath = effectivePkg,
        imports = DataImports,
        objects = Nil,
        caseClasses = Nil,
        enums = List(
          Code.Enum(
            name = scalaName,
            cases = cases,
            caseNames = enumDef.values.map(_._1),
            discriminator = None,
            noDiscriminator = true,
            schema = true,
          ),
        ),
      )
    }

    val serviceFiles: List[Code.File] = protobuf.services.map { service =>
      val className = scalaTypeName(List(service.name))
      val endpoints = service.methods.map { method =>
        val endpoint = Code.EndpointCode(
          method = Method.POST,
          pathPatternCode = Code.PathPatternCode(
            List(
              Code.PathSegmentCode(service.name, Code.CodecType.Literal),
              Code.PathSegmentCode(method.name, Code.CodecType.Literal),
            ),
          ),
          queryParamsCode = Set.empty,
          headersCode = Code.HeadersCode.empty,
          inCode = Code.InCode(
            inType = resolveName(method.inputType),
            name = None,
            doc = None,
            streaming = false,
            mediaType = Some("application/grpc"),
          ),
          outCodes = List(
            Code.OutCode(
              outType = resolveName(method.outputType),
              status = Status.Ok,
              mediaType = Some("application/grpc"),
              doc = None,
              streaming = false,
            ),
          ),
          errorsCode = Nil,
          authTypeCode = None,
          doc = Some(NonWireDescriptorDoc),
        )
        Code.Field(method.name, ProtoFieldNames) -> endpoint
      }.toMap
      Code.File(
        path = effectivePkg :+ s"$className.scala",
        pkgPath = effectivePkg,
        imports = Nil,
        objects = List(
          Code.Object(
            name = className,
            extensions = Nil,
            schema = None,
            endpoints = endpoints,
            objects = Nil,
            caseClasses = Nil,
            enums = Nil,
          ),
        ),
        caseClasses = Nil,
        enums = Nil,
      )
    }

    Code.Files(messageFiles ++ enumFiles ++ serviceFiles)
  }

  private def validateNoStreaming(protobuf: Protobuf.File): Either[String, Unit] = {
    val streaming = for {
      service <- protobuf.services
      method  <- service.methods
      if method.clientStreaming || method.serverStreaming
    } yield {
      val kind =
        if (method.clientStreaming && method.serverStreaming) "bidirectional streaming"
        else if (method.clientStreaming) "client streaming"
        else "server streaming"
      s"${service.name}.${method.name} ($kind)"
    }
    if (streaming.isEmpty) Right(())
    else
      Left(
        s"Cannot generate gRPC streaming method(s) ${streaming.mkString(", ")}: this generator emits " +
          "non-wire HTTP endpoint descriptors, not wire-compatible gRPC (no protobuf binary framing, " +
          "HTTP/2 stream semantics, grpc-status trailers, or streaming support).",
      )
  }

  private final case class FlatMessage(path: List[String], rawPath: String, fields: List[Protobuf.Field])

  private final case class FlatEnum(path: List[String], rawPath: String, values: List[(String, Int)])

  private def flattenMessages(prefix: List[String], messages: List[Protobuf.Message]): List[FlatMessage] =
    messages.flatMap { message =>
      val path    = prefix :+ message.name
      val rawPath = path.mkString(".")
      val own     = FlatMessage(path, rawPath, message.fields)
      own :: flattenMessages(path, message.nestedMessages)
    }

  private def flattenEnums(prefix: List[String], enums: List[Protobuf.EnumDef]): List[FlatEnum] =
    enums.map { enumDef =>
      val path = prefix :+ enumDef.name
      FlatEnum(path, path.mkString("."), enumDef.values)
    }

  private def collectNestedEnums(prefix: List[String], messages: List[Protobuf.Message]): List[FlatEnum] =
    messages.flatMap { message =>
      val path = prefix :+ message.name
      flattenEnums(path, message.nestedEnums) ++ collectNestedEnums(path, message.nestedMessages)
    }

  private def scalaTypeName(path: List[String]): String = {
    val words = path.flatMap(_.split("[^A-Za-z0-9]+").toList.filter(_.nonEmpty))
    val name  = words.map(w => s"${w.head.toUpper}${w.tail}").mkString
    val safe  = if (name.isEmpty) "Generated" else name
    if (safe.head.isDigit) "_" + safe else safe
  }
}
