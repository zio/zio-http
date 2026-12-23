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
package zio.http.gen.scala

import zio.http.{Method, Status}

import zio.http.gen.openapi.Config.NormalizeFields

sealed trait Code extends Product with Serializable

object Code {
  sealed trait ScalaType extends Code { self =>
    def seq(nonEmpty: Boolean): Collection.Seq = Collection.Seq(self, nonEmpty)
    def set(nonEmpty: Boolean): Collection.Set = Collection.Set(self, nonEmpty)
    def map: Collection.Map                    = Collection.Map(self, None)
    def opt: Collection.Opt                    = Collection.Opt(self)
  }

  object ScalaType {
    case object Inferred                                   extends ScalaType
    case object Unit                                       extends ScalaType
    case object JsonAST                                    extends ScalaType
    final case class Or(left: ScalaType, right: ScalaType) extends ScalaType
  }

  final case class TypeRef(name: String) extends ScalaType

  final case class Files(files: List[File]) extends Code

  final case class File(
    path: List[String],
    pkgPath: List[String],
    imports: List[Import],
    objects: List[Object],
    caseClasses: List[CaseClass],
    enums: List[Enum],
  ) extends Code

  sealed trait Import extends Code

  object Import {
    def apply(name: String): Import = Absolute(name)

    final case class Absolute(path: String) extends Import
    final case class FromBase(path: String) extends Import
  }

  final case class Object(
    name: String,
    extensions: List[String],
    schema: Option[Object.SchemaCode],
    endpoints: Map[Field, EndpointCode],
    objects: List[Object],
    caseClasses: List[CaseClass],
    enums: List[Enum],
  ) extends ScalaType

  object Object {

    /** How to emit a companion schema value. */
    sealed trait SchemaCode
    object SchemaCode {
      case object DeriveSchemaGen                      extends SchemaCode
      case class AliasedNewtype(primitiveType: String) extends SchemaCode
    }

    def withDefaultSchemaDerivation(
      name: String,
      extensions: List[String],
      endpoints: Map[Field, EndpointCode],
      objects: List[Object],
      caseClasses: List[CaseClass],
      enums: List[Enum],
    ): Object =
      Object(name, extensions, Some(SchemaCode.DeriveSchemaGen), endpoints, objects, caseClasses, enums)

    def schemaCompanion(name: String): Object = withDefaultSchemaDerivation(
      name = name,
      extensions = Nil,
      endpoints = Map.empty,
      objects = Nil,
      caseClasses = Nil,
      enums = Nil,
    )

    def apply(name: String, endpoints: Map[Field, EndpointCode]): Object =
      Object(
        name = name,
        extensions = Nil,
        schema = None,
        endpoints = endpoints,
        objects = Nil,
        caseClasses = Nil,
        enums = Nil,
      )
  }

  final case class CaseClass(
    name: String,
    fields: List[Field],
    companionObject: Option[Object],
    mixins: List[String],
    emitDefaultCompanion: Boolean = true,
  ) extends ScalaType

  object CaseClass {
    def apply(name: String, mixins: List[String]): CaseClass = CaseClass(name, Nil, None, mixins)
  }

  final case class Enum(
    name: String,
    cases: List[CaseClass],
    caseNames: List[String] = Nil,
    discriminator: Option[String] = None,
    noDiscriminator: Boolean = false,
    schema: Boolean = true,
    abstractMembers: List[Field] = Nil,
  ) extends ScalaType

  final case class Annotation(value: String, imports: List[Code.Import]) extends Code

  sealed abstract case class Field private (name: String, fieldType: ScalaType, annotations: List[Annotation])
      extends Code {
    def copy(fieldType: ScalaType = fieldType, annotations: List[Annotation] = annotations): Field =
      new Field(name, fieldType, annotations) {}
  }

  object Field {

    private val keywords: Set[String] = Set(
      "abstract",
      "case",
      "catch",
      "class",
      "def",
      "do",
      "else",
      "enum",
      "export",
      "extends",
      "false",
      "final",
      "finally",
      "for",
      "forSome",
      "given",
      "if",
      "implicit",
      "import",
      "lazy",
      "match",
      "new",
      "null",
      "object",
      "override",
      "package",
      "private",
      "protected",
      "return",
      "sealed",
      "super",
      "then",
      "this",
      "throw",
      "trait",
      "true",
      "try",
      "type",
      "val",
      "var",
      "while",
      "with",
      "yield",
    )

    private val identifier = "[A-Za-z_][A-Za-z0-9_]*".r

    def mkValidTermName(term: String): String =
      if (term.nonEmpty && identifier.matches(term) && !keywords.contains(term)) term
      else {
        val cleaned = term.filterNot(_ == '`')
        "`" + (if (cleaned.isEmpty) "_field" else cleaned) + "`"
      }

    def apply(name: String): Field =
      apply(name, ScalaType.Inferred)

    def apply(name: String, conf: NormalizeFields): Field =
      apply(name, ScalaType.Inferred, conf)

    def apply(name: String, fieldType: ScalaType): Field =
      apply(name, fieldType, zio.http.gen.openapi.Config.default.fieldNamesNormalization)

    def apply(name: String, fieldType: ScalaType, conf: NormalizeFields): Field =
      apply(name, fieldType, Nil, conf)

    def apply(name: String, fieldType: ScalaType, annotation: Annotation, conf: NormalizeFields): Field =
      apply(name, fieldType, List(annotation), conf)

    def apply(name: String, fieldType: ScalaType, annotations: List[Annotation], conf: NormalizeFields): Field = {
      val normalized =
        conf.manualOverrides.get(name).orElse(if (conf.enableAutomatic) normalize(name) else None)

      val (validName, renameAnnotation) = normalized match {
        case Some(candidate) if candidate.nonEmpty && !candidate.exists(_.isWhitespace) =>
          val candidateValid = mkValidTermName(candidate)
          val originalValid  = mkValidTermName(name)
          if (candidateValid == originalValid) candidateValid -> None
          else
            candidateValid                                    -> Some(
              Annotation(
                s"@Modifier.rename(${escapeScalaString(name)})",
                List(Import("zio.blocks.schema.Modifier")),
              ),
            )
        case _                                                                          =>
          mkValidTermName(name) -> None
      }

      val allAnnotations = renameAnnotation.fold(annotations)(annotations.::)
      new Field(validName, fieldType, allAnnotations.sortBy(_.value)) {}
    }

    private val regex = "(?<=[a-z0-9])(?=[A-Z0-9])|(?<=[A-Z0-9])(?=[A-Z0-9][a-z0-9])|[^a-zA-Z0-9]+"

    def normalize(name: String): Option[String] =
      name
        .split(regex)
        .toList match {
        case Nil          => None
        case head :: tail =>
          val normalized = (head.toLowerCase :: tail.map(_.capitalize)).mkString
          if (normalized == name) None
          else Some(normalized)
      }

    def escapeScalaString(value: String): String =
      "\"" + value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t") + "\""
  }

  sealed trait Collection extends ScalaType {
    def elementType: ScalaType
  }

  object Collection {
    final case class Seq(elementType: ScalaType, nonEmpty: Boolean)           extends Collection
    final case class Set(elementType: ScalaType, nonEmpty: Boolean)           extends Collection
    final case class Map(elementType: ScalaType, keysType: Option[ScalaType]) extends Collection
    final case class Opt(elementType: ScalaType)                              extends Collection
  }

  sealed trait Primitive extends ScalaType

  object Primitive {
    case object ScalaInt       extends Primitive
    case object ScalaLong      extends Primitive
    case object ScalaDouble    extends Primitive
    case object ScalaFloat     extends Primitive
    case object ScalaChar      extends Primitive
    case object ScalaByte      extends Primitive
    case object ScalaShort     extends Primitive
    case object ScalaBoolean   extends Primitive
    case object ScalaUnit      extends Primitive
    case object ScalaUUID      extends Primitive
    case object ScalaLocalDate extends Primitive
    case object ScalaInstant   extends Primitive
    case object ScalaTime      extends Primitive
    case object ScalaDuration  extends Primitive
    case object ScalaString    extends Primitive
  }

  final case class EndpointCode(
    method: Method,
    pathPatternCode: PathPatternCode,
    queryParamsCode: Set[QueryParamCode],
    headersCode: HeadersCode,
    inCode: InCode,
    outCodes: List[OutCode],
    errorsCode: List[OutCode],
    authTypeCode: Option[AuthTypeCode],
    doc: Option[String] = None,
  ) extends Code

  final case class PathPatternCode(segments: List[PathSegmentCode])
  final case class PathSegmentCode(name: String, segmentType: CodecType)
  object PathSegmentCode {
    def apply(name: String): PathSegmentCode = PathSegmentCode(name, CodecType.Literal)
  }
  sealed trait CodecType
  object CodecType       {
    case object Boolean                                            extends CodecType
    case object Int                                                extends CodecType
    case object Literal                                            extends CodecType
    case object Long                                               extends CodecType
    case object String                                             extends CodecType
    case object UUID                                               extends CodecType
    case object LocalDate                                          extends CodecType
    case object LocalTime                                          extends CodecType
    case object Duration                                           extends CodecType
    case object Instant                                            extends CodecType
    case class Aliased(underlying: CodecType, newtypeName: String) extends CodecType
    case class SeqOf(elementType: CodecType, nonEmpty: Boolean)    extends CodecType
    case class SetOf(elementType: CodecType, nonEmpty: Boolean)    extends CodecType
  }
  final case class QueryParamCode(name: String, queryType: CodecType)
  final case class HeadersCode(headers: List[HeaderCode])
  object HeadersCode     { val empty: HeadersCode = HeadersCode(Nil)                                         }
  final case class HeaderCode(name: String)
  final case class InCode(
    inType: String,
    name: Option[String],
    doc: Option[String],
    streaming: Boolean,
    mediaType: Option[String] = None,
  )
  object InCode          { def apply(inType: String): InCode = InCode(inType, None, None, streaming = false) }
  final case class OutCode(
    outType: String,
    status: Status,
    mediaType: Option[String],
    doc: Option[String],
    streaming: Boolean,
  )
  object OutCode         {
    def apply(outType: String, status: Status): OutCode = OutCode(outType, status, None, None, streaming = false)
    def json(outType: String, status: Status): OutCode  =
      OutCode(outType, status, Some("application/json"), None, streaming = false)
  }

  final case class AuthTypeCode(authType: String) extends Code
}
