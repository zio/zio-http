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
package zio.http.gen.openapi

import scala.collection.mutable
import scala.util.control.NonFatal

import zio.blocks.openapi._
import zio.blocks.schema.json.Json
import zio.http.{Method, Status}

import zio.http.gen.scala.Code._
import zio.http.gen.scala.{Code, CodeGen}

object EndpointGen {

  private val DataImports = List(
    Code.Import("zio.blocks.schema.*"),
  )

  private val RequestBodyRef = "#/components/requestBodies/(.*)".r
  private val ParameterRef   = "#/components/parameters/(.*)".r
  private val SchemaRef      = "#/components/schemas/(.*)".r
  private val ResponseRef    = "#/components/responses/(.*)".r

  /** Parses an OpenAPI JSON document using zio-blocks' OpenAPI codec. */
  def parse(json: String): Either[String, OpenAPI] =
    Json.parse(json).left.map(_.getMessage).flatMap { parsed =>
      try Right(OpenAPICodec.openAPICodec.decodeValue(parsed))
      catch {
        case NonFatal(error) => Left(Option(error.getMessage).getOrElse(error.toString))
      }
    }

  /** Parses OpenAPI JSON and generates Scala source files. */
  def fromOpenAPI(json: String): Either[String, Code.Files] =
    fromOpenAPI(json, Config.default)

  /** Parses OpenAPI JSON and generates Scala source files. */
  def fromOpenAPI(json: String, config: Config): Either[String, Code.Files] =
    parse(json).flatMap { api =>
      try Right(fromOpenAPI(api, config))
      catch {
        case NonFatal(error) => Left(Option(error.getMessage).getOrElse(error.toString))
      }
    }

  /**
   * Generates Scala source files from an already parsed zio-blocks OpenAPI
   * document.
   */
  def fromOpenAPI(openAPI: OpenAPI, config: Config = Config.default): Code.Files =
    new Generator(openAPI, config).generate()

  /** Renders the generated files keyed by relative path. */
  def generateString(
    openAPI: OpenAPI,
    config: Config = Config.default,
    basePackage: String = "test",
  ): Map[String, String] =
    CodeGen.renderedFiles(fromOpenAPI(openAPI, config), basePackage)

  /**
   * Parses OpenAPI JSON and renders the generated files keyed by relative path.
   */
  def generateString(json: String): Either[String, Map[String, String]] =
    generateString(json, Config.default, "test")

  /**
   * Parses OpenAPI JSON and renders the generated files keyed by relative path.
   */
  def generateString(
    json: String,
    config: Config,
    basePackage: String,
  ): Either[String, Map[String, String]] =
    fromOpenAPI(json, config).map(CodeGen.renderedFiles(_, basePackage))

  private sealed trait SchemaShape
  private object SchemaShape {
    final case class Primitive(kind: PrimKind)                                    extends SchemaShape
    final case class ArrayOf(items: SchemaShape, unique: Boolean)                 extends SchemaShape
    final case class MapOf(value: SchemaShape)                                    extends SchemaShape
    final case class Obj(
      properties: List[(String, SchemaShape, Boolean)],
      additional: Option[SchemaShape],
    ) extends SchemaShape
    final case class Ref(name: String)                                            extends SchemaShape
    final case class Enumeration(values: List[String])                            extends SchemaShape
    final case class Union(alts: List[SchemaShape], mapping: Map[String, String]) extends SchemaShape
    final case class AllOf(parts: List[SchemaShape])                              extends SchemaShape
    case object AnyShape                                                          extends SchemaShape
  }

  private sealed trait PrimKind
  private object PrimKind {
    case object PString                         extends PrimKind
    case object PInt                            extends PrimKind
    case object PLong                           extends PrimKind
    case object PDouble                         extends PrimKind
    case object PFloat                          extends PrimKind
    case object PBoolean                        extends PrimKind
    case object PUUID                           extends PrimKind
    case object PDate                           extends PrimKind
    case object PDateTime                       extends PrimKind
    case object PTime                           extends PrimKind
    case object PDuration                       extends PrimKind
    case object PUnit                           extends PrimKind
    final case class PCustom(scalaType: String) extends PrimKind
  }

  private final class Generator(openAPI: OpenAPI, config: Config) {

    config.stringFormatTypes.foreach { case (format, scalaType) =>
      if (format.trim.isEmpty || scalaType.trim.isEmpty)
        throw new IllegalArgumentException(
          s"Invalid stringFormatTypes entry: format and Scala type must be non-empty (got '$format' -> '$scalaType')",
        )
    }

    private val componentSchemas: Map[String, ReferenceOr[SchemaObject]] =
      openAPI.components.map(_.schemas.toList.toMap).getOrElse(Map.empty)

    private val componentRawCache       = mutable.Map.empty[String, Json]
    private val resolvedComponentCache  = mutable.Map.empty[String, SchemaShape]
    private val aliasTargets            = mutable.Map.empty[String, String]
    private val consumedByUnion         = mutable.Map.empty[String, String]
    private val namedComponentCache     = mutable.Map.empty[String, Boolean]
    private val generatedComponentNames = mutable.Map.empty[String, String]

    def generate(): Code.Files = {
      indexComponents()
      val componentFiles = generateComponents()
      val pathFiles      = generatePaths()
      Code.Files(componentFiles ++ pathFiles)
    }

    // -------------------------------------------------------------------------
    // Component indexing
    // -------------------------------------------------------------------------

    private def indexComponents(): Unit = {
      componentSchemas.keys.toList.sorted.foreach { name =>
        componentRaw(name).foreach { raw =>
          val shape = analyze(raw)
          shape match {
            case SchemaShape.Ref(target)                              =>
              aliasTargets.update(name, target)
              namedComponentCache.update(name, namedComponent(target, Set(name)))
            case SchemaShape.Union(alts, _) if alts.exists(isComplex) =>
              namedComponentCache.update(name, true)
              alts.foreach {
                case SchemaShape.Ref(target) =>
                  if (!consumedByUnion.contains(target) && target != name) consumedByUnion.update(target, name)
                case _                       => ()
              }
            case _: SchemaShape.Obj                                   => namedComponentCache.update(name, true)
            case _: SchemaShape.Enumeration                           => namedComponentCache.update(name, true)
            case SchemaShape.AllOf(parts)                             =>
              namedComponentCache.update(name, flattenAllOf(parts, Set(name)).isInstanceOf[SchemaShape.Obj])
            case _                                                    => namedComponentCache.update(name, false)
          }
        }
      }
    }

    private def namedComponent(name: String, visited: Set[String]): Boolean = {
      if (visited.contains(name)) false
      else
        componentRaw(name).exists { raw =>
          analyze(raw) match {
            case SchemaShape.Ref(target)    => namedComponent(target, visited + name)
            case _: SchemaShape.Obj         => true
            case _: SchemaShape.Enumeration => true
            case SchemaShape.Union(alts, _) =>
              alts.exists {
                case _: SchemaShape.Obj         => true
                case SchemaShape.Ref(target)    => namedComponent(target, visited + name)
                case _: SchemaShape.Enumeration => true
                case _                          => false
              }
            case SchemaShape.AllOf(_)       => true
            case _                          => false
          }
        }
    }

    private def isComplex(shape: SchemaShape): Boolean = shape match {
      case _: SchemaShape.Obj         => true
      case _: SchemaShape.Enumeration => true
      case SchemaShape.Ref(name)      => namedComponent(name, Set.empty)
      case SchemaShape.Union(alts, _) => alts.exists(isComplex)
      case SchemaShape.AllOf(_)       => true
      case _                          => false
    }

    private def componentRaw(name: String): Option[Json] =
      componentRawCache.get(name).orElse {
        componentSchemas.get(name).flatMap {
          case ReferenceOr.Value(schema)  =>
            val json = schema.toJson
            componentRawCache.update(name, json)
            Some(json)
          case ReferenceOr.Ref(reference) =>
            reference.`$ref` match {
              case SchemaRef(target) if target != name =>
                componentRaw(target).map { raw =>
                  componentRawCache.update(name, raw)
                  raw
                }
              case _                                   =>
                throw new IllegalArgumentException(s"Unsupported schema reference: ${reference.`$ref`}")
            }
        }
      }

    private def resolveAlias(name: String, visited: Set[String]): String =
      if (visited.contains(name)) name
      else
        aliasTargets.get(name) match {
          case Some(target) => resolveAlias(target, visited + name)
          case None         => name
        }

    private def componentTypeName(name: String): String =
      generatedComponentNames.getOrElseUpdate(name, sanitizeTypeName(name))

    // -------------------------------------------------------------------------
    // Schema analysis
    // -------------------------------------------------------------------------

    private def analyze(json: Json): SchemaShape = json match {
      case obj: Json.Object                 => analyzeObject(obj)
      case bool: Json.Boolean if bool.value => SchemaShape.AnyShape
      case _                                => SchemaShape.AnyShape
    }

    private def analyzeObject(obj: Json.Object): SchemaShape = {
      val fields = obj.value.toList.toMap

      def stringField(key: String): Option[String] = fields.get(key).collect { case Json.String(v) => v }
      def boolField(key: String): Boolean          = fields.get(key).exists {
        case Json.Boolean(v) => v
        case _               => false
      }

      stringField("$ref") match {
        case Some(ref) =>
          ref match {
            case SchemaRef(name) => SchemaShape.Ref(name)
            case other => throw new IllegalArgumentException(s"Only internal schema refs are supported: $other")
          }
        case None      =>
          val unionAlts  = fields.get("oneOf").orElse(fields.get("anyOf")).collect { case arr: Json.Array =>
            arr.value.toList.map(analyze)
          }
          val typeName   = fields.get("type") match {
            case Some(Json.String(t))  => Some(t)
            case Some(arr: Json.Array) => arr.value.collectFirst { case Json.String(s) if s != "null" => s }
            case _                     => None
          }
          val additional = fields.get("additionalProperties") match {
            case Some(ap: Json.Object)    => Some(analyze(ap))
            case Some(Json.Boolean(true)) => Some(SchemaShape.AnyShape)
            case _                        => None
          }
          unionAlts match {
            case Some(alts) =>
              val mapping = fields.get("discriminator") match {
                case Some(d: Json.Object) =>
                  d.value.collectFirst { case ("mapping", m: Json.Object) =>
                    m.value.collect { case (k, Json.String(v)) =>
                      k -> v.split('/').lastOption.getOrElse(v)
                    }.toMap
                  }.getOrElse(Map.empty)
                case _                    => Map.empty
              }
              SchemaShape.Union(alts, mapping)
            case None       =>
              fields.get("allOf") match {
                case Some(arr: Json.Array) =>
                  SchemaShape.AllOf(arr.value.toList.map(analyze))
                case _                     =>
                  fields.get("enum") match {
                    case Some(arr: Json.Array) if arr.value.exists(_.isInstanceOf[Json.String]) =>
                      SchemaShape.Enumeration(arr.value.collect { case Json.String(s) => s }.toList)
                    case _                                                                      =>
                      fields.get("properties") match {
                        case Some(props: Json.Object) =>
                          val reqNames   = fields
                            .get("required")
                            .collect { case arr: Json.Array =>
                              arr.value.collect { case Json.String(s) => s }.toSet
                            }
                            .getOrElse(Set.empty)
                          val properties = props.value.toList.map { case (propName, propSchema) =>
                            (propName, analyze(propSchema), reqNames.contains(propName))
                          }
                          SchemaShape.Obj(properties, additional)
                        case _                        =>
                          typeName match {
                            case Some("array")   =>
                              val items  = fields.get("items").map(analyze).getOrElse(SchemaShape.AnyShape)
                              val unique = boolField("uniqueItems")
                              SchemaShape.ArrayOf(items, unique)
                            case Some("object")  =>
                              additional match {
                                case Some(value) => SchemaShape.MapOf(value)
                                case None        => SchemaShape.Obj(Nil, None)
                              }
                            case Some("string")  =>
                              SchemaShape.Primitive(primitiveString(stringField("format")))
                            case Some("integer") =>
                              val format = stringField("format")
                              SchemaShape.Primitive(if (format.contains("int64")) PrimKind.PLong else PrimKind.PInt)
                            case Some("number")  =>
                              val format = stringField("format")
                              SchemaShape.Primitive(if (format.contains("float")) PrimKind.PFloat else PrimKind.PDouble)
                            case Some("boolean") => SchemaShape.Primitive(PrimKind.PBoolean)
                            case Some("null")    => SchemaShape.Primitive(PrimKind.PUnit)
                            case _               =>
                              if (fields.contains("items"))
                                SchemaShape.ArrayOf(
                                  fields.get("items").map(analyze).getOrElse(SchemaShape.AnyShape),
                                  boolField("uniqueItems"),
                                )
                              else
                                additional match {
                                  case Some(value) if !fields.contains("properties") => SchemaShape.MapOf(value)
                                  case _                                             => SchemaShape.AnyShape
                                }
                          }
                      }
                  }
              }
          }
      }
    }

    private def primitiveString(format: Option[String]): PrimKind = format match {
      case Some(f) if config.stringFormatTypes.contains(f) => PrimKind.PCustom(config.stringFormatTypes(f).trim)
      case Some("uuid")                                    => PrimKind.PUUID
      case Some("date")                                    => PrimKind.PDate
      case Some("date-time")                               => PrimKind.PDateTime
      case Some("time")                                    => PrimKind.PTime
      case Some("duration")                                => PrimKind.PDuration
      case _                                               => PrimKind.PString
    }

    private def flattenAllOf(parts: List[SchemaShape], visited: Set[String]): SchemaShape = {
      val flattened  = parts.flatMap {
        case SchemaShape.Ref(name) if !visited.contains(name) =>
          componentRaw(name).map(raw => flattenAllOf(List(analyze(raw)), visited + name)).toList
        case SchemaShape.AllOf(nested)                        => List(flattenAllOf(nested, visited))
        case other                                            => List(other)
      }
      val objects    = flattened.collect { case o: SchemaShape.Obj => o }
      val additional = objects.flatMap(_.additional).headOption.orElse {
        flattened.collectFirst { case SchemaShape.MapOf(v) => v }
      }
      val properties = objects
        .flatMap(_.properties)
        .foldLeft((Set.empty[String], List.empty[(String, SchemaShape, Boolean)])) {
          case ((seen, acc), (name, _, _)) if seen.contains(name) => (seen, acc)
          case ((seen, acc), prop @ (name, _, _))                 => (seen + name, acc :+ prop)
        }
        ._2
      SchemaShape.Obj(properties, additional)
    }

    // -------------------------------------------------------------------------
    // Component generation
    // -------------------------------------------------------------------------

    private def generateComponents(): List[Code.File] =
      componentSchemas.keys.toList.sorted.flatMap { name =>
        if (consumedByUnion.contains(name)) None
        else if (aliasTargets.contains(name)) None
        else {
          val raw = componentRaw(name)
          raw.flatMap { schema =>
            val shape    = analyze(schema) match {
              case SchemaShape.AllOf(parts) => flattenAllOf(parts, Set(name))
              case other                    => other
            }
            val typeName = componentTypeName(name)
            val ctx      = new EmitContext(Set.empty)
            shape match {
              case obj: SchemaShape.Obj                                     =>
                toScalaType(typeName, obj, ctx, emitNamed = true)
                Some(
                  Code.File(
                    path = List("component", s"$typeName.scala"),
                    pkgPath = List("component"),
                    imports = DataImports,
                    objects = Nil,
                    caseClasses = ctx.caseClasses.toList,
                    enums = ctx.enums.toList,
                  ),
                )
              case SchemaShape.Enumeration(values)                          =>
                val enumCode = enumerationToEnum(typeName, values, ctx)
                Some(
                  Code.File(
                    path = List("component", s"$typeName.scala"),
                    pkgPath = List("component"),
                    imports = DataImports,
                    objects = Nil,
                    caseClasses = Nil,
                    enums = List(enumCode),
                  ),
                )
              case union: SchemaShape.Union if union.alts.exists(isComplex) =>
                toScalaType(typeName, union, ctx, emitNamed = true)
                Some(
                  Code.File(
                    path = List("component", s"$typeName.scala"),
                    pkgPath = List("component"),
                    imports = DataImports,
                    objects = Nil,
                    caseClasses = Nil,
                    enums = ctx.enums.toList,
                  ),
                )
              case _                                                        =>
                None
            }
          }
        }
      }

    private def enumerationToEnum(name: String, values: List[String], ctx: EmitContext): Code.Enum = {
      val used  = mutable.Set.empty[String]
      val cases = values.map { value =>
        val base   = sanitizeTypeName(value) match {
          case "" => "Value"
          case x  => x
        }
        var unique = base
        var i      = 2
        while (used.contains(unique)) {
          unique = base + i
          i += 1
        }
        used += unique
        Code.CaseClass(unique, Nil, None, List(name))
      }
      Code.Enum(
        name = name,
        cases = cases,
        caseNames = values,
        discriminator = None,
        noDiscriminator = true,
        schema = true,
      )
    }

    private final class EmitContext(initialNames: Set[String]) {
      val caseClasses                     = mutable.ListBuffer.empty[Code.CaseClass]
      val enums                           = mutable.ListBuffer.empty[Code.Enum]
      private val usedNames               = mutable.Set.from(initialNames)
      def freshName(base: String): String = {
        val clean     = sanitizeTypeName(base) match {
          case "" => "Generated"
          case x  => x
        }
        var candidate = clean
        var idx       = 2
        while (usedNames.contains(candidate)) {
          candidate = clean + idx
          idx += 1
        }
        usedNames += candidate
        candidate
      }
    }

    private def toScalaType(
      hint: String,
      shape: SchemaShape,
      ctx: EmitContext,
      emitNamed: Boolean,
      visiting: Set[String] = Set.empty,
    ): Code.ScalaType = shape match {
      case SchemaShape.Primitive(kind) =>
        primitiveType(kind)

      case SchemaShape.ArrayOf(items, unique) =>
        val itemType = toScalaType(hint + "Item", items, ctx, emitNamed = false, visiting)
        if (unique) itemType.set(nonEmpty = false) else itemType.seq(nonEmpty = false)

      case SchemaShape.MapOf(value) =>
        val valueType = toScalaType(hint + "Value", value, ctx, emitNamed = false, visiting)
        Code.Collection.Map(valueType, None)

      case SchemaShape.Ref(rawName) =>
        val name = resolveAlias(rawName, Set.empty)
        if (namedComponentCache.getOrElse(name, namedComponent(name, visiting))) {
          val typeName = componentTypeName(name)
          consumedByUnion.get(name) match {
            case Some(unionName) => Code.TypeRef(s"${componentTypeName(unionName)}.$typeName")
            case None            => Code.TypeRef(typeName)
          }
        } else if (visiting.contains(name)) Code.TypeRef(componentTypeName(name))
        else {
          componentRaw(name) match {
            case Some(raw) =>
              toScalaType(componentTypeName(name), analyze(raw), ctx, emitNamed = false, visiting + name)
            case None      => Code.ScalaType.JsonAST
          }
        }

      case SchemaShape.Enumeration(values) =>
        if (emitNamed) {
          val enumName = ctx.freshName(hint)
          ctx.enums += enumerationToEnum(enumName, values, ctx)
          Code.TypeRef(enumName)
        } else {
          val enumName = ctx.freshName(hint)
          ctx.enums += enumerationToEnum(enumName, values, ctx)
          Code.TypeRef(enumName)
        }

      case SchemaShape.Obj(properties, additional) =>
        if (emitNamed) {
          val caseName = ctx.freshName(hint)
          val fields   = properties.map { case (propName, propShape, required) =>
            val fieldHint = caseName + sanitizeTypeName(propName)
            val baseType  = toScalaType(fieldHint, propShape, ctx, emitNamed = false, visiting)
            val fieldType = if (required) baseType else baseType.opt
            Code.Field(propName, fieldType, config.fieldNamesNormalization)
          }
          ctx.caseClasses += Code.CaseClass(
            name = caseName,
            fields = fields,
            companionObject = Some(Code.Object.schemaCompanion(caseName)),
            mixins = Nil,
          )
          Code.TypeRef(caseName)
        } else {
          val caseName = ctx.freshName(hint)
          val fields   = properties.map { case (propName, propShape, required) =>
            val fieldHint = caseName + sanitizeTypeName(propName)
            val baseType  = toScalaType(fieldHint, propShape, ctx, emitNamed = false, visiting)
            val fieldType = if (required) baseType else baseType.opt
            Code.Field(propName, fieldType, config.fieldNamesNormalization)
          }
          ctx.caseClasses += Code.CaseClass(
            name = caseName,
            fields = fields,
            companionObject = Some(Code.Object.schemaCompanion(caseName)),
            mixins = Nil,
          )
          Code.TypeRef(caseName)
        }

      case SchemaShape.Union(alts, mapping) =>
        if (alts.exists(isComplex)) {
          val unionName  = if (emitNamed) hint else ctx.freshName(hint)
          val used       = mutable.Set.empty[String]
          val caseBuffer = mutable.ListBuffer.empty[(Code.CaseClass, Option[String])]
          alts.zipWithIndex.foreach { case (alt, index) =>
            alt match {
              case SchemaShape.Ref(rawName) =>
                val name = resolveAlias(rawName, Set.empty)
                componentRaw(name).foreach { raw =>
                  analyze(raw) match {
                    case obj: SchemaShape.Obj =>
                      val baseName = componentTypeName(name)
                      var caseName = baseName
                      var n        = 2
                      while (used.contains(caseName)) {
                        caseName = baseName + n
                        n += 1
                      }
                      used += caseName
                      val mapped   = mapping.collectFirst { case (k, v) if v == name => k }
                      val fields   = obj.properties.map { case (propName, propShape, required) =>
                        val fieldHint = unionName + caseName + sanitizeTypeName(propName)
                        val baseType  = toScalaType(fieldHint, propShape, ctx, emitNamed = false, visiting)
                        Code.Field(
                          propName,
                          if (required) baseType else baseType.opt,
                          config.fieldNamesNormalization,
                        )
                      }
                      caseBuffer += (
                        Code.CaseClass(
                          caseName,
                          fields,
                          Some(Code.Object.schemaCompanion(caseName)),
                          List(unionName),
                        ) -> mapped
                      )
                    case _                    => ()
                  }
                }
              case obj: SchemaShape.Obj     =>
                val baseName = sanitizeTypeName(unionName + s"Variant${index + 1}")
                var caseName = baseName
                var n        = 2
                while (used.contains(caseName)) {
                  caseName = baseName + n
                  n += 1
                }
                used += caseName
                val fields   = obj.properties.map { case (propName, propShape, required) =>
                  val fieldHint = unionName + caseName + sanitizeTypeName(propName)
                  val baseType  = toScalaType(fieldHint, propShape, ctx, emitNamed = false, visiting)
                  Code.Field(propName, if (required) baseType else baseType.opt, config.fieldNamesNormalization)
                }
                caseBuffer += (
                  Code.CaseClass(caseName, fields, Some(Code.Object.schemaCompanion(caseName)), List(unionName)) ->
                    None
                )
              case _                        => ()
            }
          }
          val cases      = caseBuffer.map(_._1).toList
          val mapped     = caseBuffer.map(_._2).toList
          val caseNames  =
            if (mapped.nonEmpty && mapped.forall(_.isDefined)) mapped.flatten else Nil
          ctx.enums += Code.Enum(
            name = unionName,
            cases = cases,
            caseNames = caseNames,
            discriminator = None,
            noDiscriminator = caseNames.isEmpty,
            schema = true,
          )
          Code.TypeRef(unionName)
        } else {
          alts match {
            case Nil          => Code.ScalaType.JsonAST
            case head :: tail =>
              tail.foldLeft(toScalaType(hint, head, ctx, emitNamed = false, visiting)) { (acc, alt) =>
                Code.ScalaType.Or(acc, toScalaType(hint, alt, ctx, emitNamed = false, visiting))
              }
          }
        }

      case SchemaShape.AllOf(parts) =>
        toScalaType(hint, flattenAllOf(parts, Set.empty), ctx, emitNamed, visiting)

      case SchemaShape.AnyShape =>
        Code.ScalaType.JsonAST
    }

    private def primitiveType(kind: PrimKind): Code.ScalaType = kind match {
      case PrimKind.PString            => Code.Primitive.ScalaString
      case PrimKind.PInt               => Code.Primitive.ScalaInt
      case PrimKind.PLong              => Code.Primitive.ScalaLong
      case PrimKind.PDouble            => Code.Primitive.ScalaDouble
      case PrimKind.PFloat             => Code.Primitive.ScalaFloat
      case PrimKind.PBoolean           => Code.Primitive.ScalaBoolean
      case PrimKind.PUUID              => Code.Primitive.ScalaUUID
      case PrimKind.PDate              => Code.Primitive.ScalaLocalDate
      case PrimKind.PDateTime          => Code.Primitive.ScalaInstant
      case PrimKind.PTime              => Code.Primitive.ScalaTime
      case PrimKind.PDuration          => Code.Primitive.ScalaDuration
      case PrimKind.PUnit              => Code.ScalaType.Unit
      case PrimKind.PCustom(scalaType) => Code.TypeRef(scalaType)
    }

    private def codecTypeFor(rawSchema: Json, fallback: CodecType = CodecType.String): CodecType = {
      def go(shape: SchemaShape, visited: Set[String]): CodecType = shape match {
        case SchemaShape.Primitive(kind)        =>
          kind match {
            case PrimKind.PInt       => CodecType.Int
            case PrimKind.PLong      => CodecType.Long
            case PrimKind.PBoolean   => CodecType.Boolean
            case PrimKind.PUUID      => CodecType.UUID
            case PrimKind.PDate      => CodecType.LocalDate
            case PrimKind.PDateTime  => CodecType.Instant
            case PrimKind.PTime      => CodecType.LocalTime
            case PrimKind.PDuration  => CodecType.Duration
            case PrimKind.PCustom(t) =>
              t.trim match {
                case "String" | "java.lang.String"       => CodecType.String
                case "Int" | "scala.Int"                 => CodecType.Int
                case "Long" | "scala.Long"               => CodecType.Long
                case "Boolean" | "scala.Boolean"         => CodecType.Boolean
                case "UUID" | "java.util.UUID"           => CodecType.UUID
                case "Instant" | "java.time.Instant"     => CodecType.Instant
                case "LocalDate" | "java.time.LocalDate" => CodecType.LocalDate
                case "LocalTime" | "java.time.LocalTime" => CodecType.LocalTime
                case "Duration" | "java.time.Duration"   => CodecType.Duration
                case _                                   => CodecType.String
              }
            case _                   => CodecType.String
          }
        case SchemaShape.Ref(name)              =>
          val resolved = resolveAlias(name, Set.empty)
          if (visited.contains(resolved)) CodecType.String
          else
            componentRaw(resolved) match {
              case Some(raw) => go(analyze(raw), visited + resolved)
              case None      => CodecType.String
            }
        case SchemaShape.ArrayOf(items, unique) =>
          val inner = go(items, visited)
          if (unique) CodecType.SetOf(inner, nonEmpty = false) else CodecType.SeqOf(inner, nonEmpty = false)
        case SchemaShape.Enumeration(_)         => CodecType.String
        case _                                  => fallback
      }
      go(analyze(rawSchema), Set.empty)
    }

    // -------------------------------------------------------------------------
    // Path / endpoint generation
    // -------------------------------------------------------------------------

    private def generatePaths(): List[Code.File] = {
      val paths = openAPI.paths.map(_.paths.toList).getOrElse(Nil).sortBy(_._1)
      paths.flatMap { case (pathStr, pathItem) =>
        generatePathFile(pathStr, pathItem)
      }
    }

    private def generatePathFile(path: String, pathItem: PathItem): Option[Code.File] = {
      val cleanSegments        = path
        .stripPrefix("/")
        .split('/')
        .toList
        .filter(_.nonEmpty)
      val segments             =
        if (cleanSegments.isEmpty) Nil
        else if (cleanSegments.length == 1) cleanSegments
        else cleanSegments
      val (pkgPath, className) =
        if (segments.isEmpty) (Nil, "Root")
        else {
          val lastRaw = segments.last
          val last    = sanitizePathSegment(lastRaw.stripPrefix("{").stripSuffix("}"))
          val pkg     = segments.init.map(seg => sanitizePathSegment(seg.stripPrefix("{").stripSuffix("}")))
          (pkg, capitalize(last))
        }

      val pathParams = collectParameters(pathItem.parameters.toList ++ Nil)

      val operations: List[(Method, Operation)] = List(
        pathItem.get.map(Method.GET -> _),
        pathItem.post.map(Method.POST -> _),
        pathItem.put.map(Method.PUT -> _),
        pathItem.delete.map(Method.DELETE -> _),
        pathItem.patch.map(Method.PATCH -> _),
        pathItem.head.map(Method.HEAD -> _),
        pathItem.options.map(Method.OPTIONS -> _),
        pathItem.trace.map(Method.TRACE -> _),
      ).flatten.sortBy(_._1.toString)

      if (operations.isEmpty) return None

      val anonCtx      = new EmitContext(Set(className))
      val extraImports = mutable.ListBuffer.empty[Code.Import]
      val endpoints    = operations.map { case (method, op) =>
        val params                  = mergeParameters(pathParams, collectParameters(op.parameters.toList))
        val (endpointCode, imports) = generateEndpoint(path, segments, method, op, params, pathItem, anonCtx)
        extraImports ++= imports
        Code.Field(operationFieldName(op, method, Set.empty), config.fieldNamesNormalization) -> endpointCode
      }

      // Ensure duplicate operation names do not overwrite each other.
      val uniqueEndpoints = {
        val used = mutable.Set.empty[String]
        endpoints.map { case (field, endpoint) =>
          var candidate = field
          var idx       = 2
          while (used.contains(candidate.name)) {
            candidate = Code.Field(field.name.stripPrefix("`").stripSuffix("`") + idx, config.fieldNamesNormalization)
            idx += 1
          }
          used += candidate.name
          candidate -> endpoint
        }.toMap
      }

      val obj = Code.Object(
        name = className,
        extensions = Nil,
        schema = None,
        endpoints = uniqueEndpoints,
        objects = Nil,
        caseClasses = anonCtx.caseClasses.toList,
        enums = anonCtx.enums.toList,
      )

      Some(
        Code.File(
          path = pkgPath :+ s"$className.scala",
          pkgPath = pkgPath,
          imports = (Code.Import.FromBase("component._") :: extraImports.toList).distinct,
          objects = List(obj),
          caseClasses = Nil,
          enums = Nil,
        ),
      )
    }

    private def sanitizePathSegment(segment: String): String = {
      val cleaned = segment.replaceAll("[^A-Za-z0-9_]", "_")
      if (cleaned.isEmpty) "root" else cleaned
    }

    private def capitalize(value: String): String =
      if (value.isEmpty) value else s"${value.head.toUpper}${value.tail}"

    private def sanitizeTypeName(raw: String): String = {
      val words    = raw.split("[^A-Za-z0-9]+").toList.filter(_.nonEmpty)
      val combined = words.map(w => s"${w.head.toUpper}${w.tail}").mkString
      val result   = if (combined.isEmpty) "Generated" else combined
      if (result.head.isDigit) "_" + result else result
    }

    private def operationFieldName(op: Operation, method: Method, used: Set[String]): String = {
      val base  = op.operationId
        .map(_.trim)
        .filter(_.nonEmpty)
        .getOrElse(method.toString.toLowerCase)
      val valid = Code.Field.mkValidTermName(base)
      if (used.contains(valid)) Code.Field.mkValidTermName(base + "_" + method.toString.toLowerCase) else valid
    }

    private def collectParameters(params: List[ReferenceOr[Parameter]]): List[Parameter] =
      params.map(resolveParameter)

    private def mergeParameters(base: List[Parameter], op: List[Parameter]): List[Parameter] = {
      val map = mutable.LinkedHashMap.empty[(String, ParameterLocation), Parameter]
      (base ++ op).foreach(p => map.update((p.name, p.in), p))
      map.values.toList
    }

    private def resolveParameter(param: ReferenceOr[Parameter]): Parameter = param match {
      case ReferenceOr.Value(value) => value
      case ReferenceOr.Ref(ref)     =>
        ref.`$ref` match {
          case ParameterRef(key) =>
            openAPI.components.flatMap(_.parameters.get(key)) match {
              case Some(next) => resolveParameter(next)
              case None       => throw new IllegalArgumentException(s"Parameter reference not found: ${ref.`$ref`}")
            }
          case other => throw new IllegalArgumentException(s"Only internal parameter refs are supported: $other")
        }
    }

    private def resolveRequestBody(body: ReferenceOr[RequestBody]): RequestBody = body match {
      case ReferenceOr.Value(value) => value
      case ReferenceOr.Ref(ref)     =>
        ref.`$ref` match {
          case RequestBodyRef(key) =>
            openAPI.components.flatMap(_.requestBodies.get(key)) match {
              case Some(next) => resolveRequestBody(next)
              case None       => throw new IllegalArgumentException(s"Request body reference not found: ${ref.`$ref`}")
            }
          case other => throw new IllegalArgumentException(s"Only internal request body refs are supported: $other")
        }
    }

    private def resolveResponse(response: ReferenceOr[Response]): Response = response match {
      case ReferenceOr.Value(value) => value
      case ReferenceOr.Ref(ref)     =>
        ref.`$ref` match {
          case ResponseRef(key) =>
            openAPI.components.flatMap(_.responses.get(key)) match {
              case Some(next) => resolveResponse(next)
              case None       => throw new IllegalArgumentException(s"Response reference not found: ${ref.`$ref`}")
            }
          case other => throw new IllegalArgumentException(s"Only internal response refs are supported: $other")
        }
    }

    private def generateEndpoint(
      path: String,
      pathSegmentsText: List[String],
      method: Method,
      op: Operation,
      params: List[Parameter],
      pathItem: PathItem,
      ctx: EmitContext,
    ): (EndpointCode, List[Code.Import]) = {
      val imports = mutable.ListBuffer.empty[Code.Import]

      val allPathParams = mergeParameters(collectParameters(pathItem.parameters.toList), params)
      val pathParamMap  =
        allPathParams.filter(_.in == ParameterLocation.Path).map(p => p.name -> p).toMap

      val segmentCodes = pathSegmentsText.map { segment =>
        if (segment.startsWith("{") && segment.endsWith("}")) {
          val name  = segment.tail.init
          val param = pathParamMap.getOrElse(
            name,
            throw new IllegalArgumentException(s"Path parameter '$name' in '$path' has no parameter definition"),
          )
          val raw   = paramSchemaJson(param, name)
          Code.PathSegmentCode(name, codecTypeFor(raw, CodecType.String))
        } else {
          Code.PathSegmentCode(segment, CodecType.Literal)
        }
      }

      val queryParams = params
        .filter(_.in == ParameterLocation.Query)
        .sortBy(_.name)
        .map { param =>
          val raw   = paramSchemaJson(param, param.name)
          val codec = codecTypeFor(raw, CodecType.String)
          Code.QueryParamCode(param.name, codec)
        }
        .toSet

      val headers = params.filter(_.in == ParameterLocation.Header).sortBy(_.name).map { param =>
        Code.HeaderCode(param.name)
      }

      val requestBodyResult = op.requestBody match {
        case None          => ("Unit", None)
        case Some(bodyRef) =>
          val body      = resolveRequestBody(bodyRef)
          val mt        = pickMediaType(body.content.toList.map(_._1))
          val mtSchema  = mt.flatMap(m => body.content.get(m))
          val schemaOpt = mtSchema.flatMap(_.schema)
          schemaOpt match {
            case None       => ("Unit", mt)
            case Some(sRef) =>
              val (tpe, tImports) = schemaRefToEndpointType("RequestBody", sRef, ctx)
              imports ++= tImports
              (tpe, mt)
          }
      }
      val inType            = requestBodyResult._1
      val inMediaType       = requestBodyResult._2

      val outCodes   = mutable.ListBuffer.empty[OutCode]
      val errorCodes = mutable.ListBuffer.empty[OutCode]
      op.responses.responses.toList.sortBy(_._1).foreach { case (codeStr, responseRef) =>
        if (codeStr == "default") ()
        else
          codeStr.toIntOption match {
            case Some(code) =>
              val response            = resolveResponse(responseRef)
              val mt                  = pickMediaType(response.content.toList.map(_._1))
              val schemaOpt           = mt.flatMap(m => response.content.get(m)).flatMap(_.schema)
              val (outType, tImports) = schemaOpt match {
                case None       => ("Unit", Nil)
                case Some(sRef) =>
                  val hint = s"Response${code}"
                  schemaRefToEndpointType(hint, sRef, ctx)
              }
              imports ++= tImports
              val out                 = OutCode(
                outType = outType,
                status = Status.fromInt(code),
                mediaType = mt,
                doc = None,
                streaming = false,
              )
              if (code >= 400) errorCodes += out else outCodes += out
            case None       =>
              if (codeStr.matches("[1-5][Xx][Xx]"))
                throw new IllegalArgumentException(
                  s"OpenAPI range response key '$codeStr' is not supported; declare explicit numeric status codes",
                )
              else
                throw new IllegalArgumentException(
                  s"Unsupported OpenAPI response key '$codeStr'; expected a numeric status code or 'default'",
                )
          }
      }

      // OpenAPI's `default` response has no direct zio-blocks Endpoint status
      // codec. Align it with the runtime's default error status (`400 Bad
      // Request`, see EndpointCodec.encodeErrorResponse) instead of an
      // arbitrary 500.
      op.responses.default.foreach { defaultRef =>
        val response            = resolveResponse(defaultRef)
        val mt                  = pickMediaType(response.content.toList.map(_._1))
        val schemaOpt           = mt.flatMap(m => response.content.get(m)).flatMap(_.schema)
        val (outType, tImports) = schemaOpt match {
          case None       => ("Unit", Nil)
          case Some(sRef) => schemaRefToEndpointType("ResponseDefault", sRef, ctx)
        }
        imports ++= tImports
        errorCodes += OutCode(outType, Status.BadRequest, mt, None, streaming = false)
      }

      val auth = determineAuth(op)

      val docText = op.description
        .orElse(op.summary)
        .map(_.toString.trim)
        .filter(_.nonEmpty)

      val code = EndpointCode(
        method = method,
        pathPatternCode = PathPatternCode(segmentCodes),
        queryParamsCode = queryParams,
        headersCode = HeadersCode(headers),
        inCode = InCode(
          inType = inType,
          name = None,
          doc = op.description.map(_.toString.trim).filter(_.nonEmpty),
          streaming = false,
          mediaType = inMediaType,
        ),
        outCodes = outCodes.toList.sortBy(_.status.code),
        errorsCode = errorCodes.toList.sortBy(_.status.code),
        authTypeCode = auth,
        doc = docText,
      )
      (code, imports.toList)
    }

    private val emptyJsonObject: Json = Json.Object(zio.blocks.chunk.Chunk.empty)

    private def paramSchemaJson(param: Parameter, name: String): Json =
      param.schema match {
        case Some(ReferenceOr.Value(schema)) => schema.toJson
        case Some(ReferenceOr.Ref(ref))      =>
          ref.`$ref` match {
            case SchemaRef(target) =>
              componentRaw(target).getOrElse(emptyJsonObject)
            case _                 => emptyJsonObject
          }
        case None                            =>
          param.content.toList.sortBy(_._1).headOption.flatMap(_._2.schema) match {
            case Some(ReferenceOr.Value(schema)) => schema.toJson
            case _                               => emptyJsonObject
          }
      }

    private def schemaRefToEndpointType(
      hint: String,
      schema: ReferenceOr[SchemaObject],
      ctx: EmitContext,
    ): (String, List[Code.Import]) = {
      val raw      = schema match {
        case ReferenceOr.Value(s) => s.toJson
        case ReferenceOr.Ref(r)   =>
          r.`$ref` match {
            case SchemaRef(name) =>
              componentRaw(name).getOrElse(
                throw new IllegalArgumentException(s"Unsupported schema reference: ${r.`$ref`}"),
              )
            case other => throw new IllegalArgumentException(s"Only internal schema refs are supported: $other")
          }
      }
      val typeName = schema match {
        case ReferenceOr.Ref(r) if r.`$ref`.startsWith("#/components/schemas/") =>
          val name = resolveAlias(r.`$ref`.stripPrefix("#/components/schemas/"), Set.empty)
          if (namedComponentCache.getOrElse(name, namedComponent(name, Set.empty))) {
            Some(componentTypeName(name))
          } else None
        case _                                                                  => None
      }
      typeName match {
        case Some(name) => (name, Nil)
        case None       =>
          val scalaType            = toScalaType(hint, analyze(raw), ctx, emitNamed = false)
          val (tImports, rendered) = CodeGen.render("")(scalaType)
          (rendered, tImports)
      }
    }

    private def pickMediaType(keys: List[String]): Option[String] = {
      if (keys.isEmpty) None
      else {
        val sorted = keys.sorted
        sorted
          .find(k => k.equalsIgnoreCase("application/json"))
          .orElse(sorted.find(k => k.toLowerCase.endsWith("+json")))
          .orElse(sorted.find(_.toLowerCase.contains("json")))
          .orElse(sorted.headOption)
      }
    }

    private def determineAuth(op: Operation): Option[AuthTypeCode] = {
      val requirements =
        if (op.security.nonEmpty) op.security.toList
        else openAPI.security.toList

      requirements.iterator
        .flatMap(_.requirements.toList.map(_._1).sorted.iterator)
        .flatMap(schemeName => schemeToAuth(schemeName))
        .nextOption()
    }

    private def schemeToAuth(name: String): Option[AuthTypeCode] = {
      val schemeOpt = openAPI.components
        .flatMap(_.securitySchemes.get(name))
        .map {
          case ReferenceOr.Value(value) => Some(value)
          case ReferenceOr.Ref(ref)     =>
            ref.`$ref` match {
              case SchemaRef(target) =>
                openAPI.components.flatMap(_.securitySchemes.get(target)).map {
                  case ReferenceOr.Value(v) => v
                  case _                    => null
                }
              case _                 => None
            }
        }
        .flatten

      schemeOpt.flatMap {
        case SecurityScheme.HTTP(scheme, _, _, _)                        =>
          scheme.toLowerCase match {
            case "bearer" => Some(AuthTypeCode("Bearer"))
            case "basic"  => Some(AuthTypeCode("Basic"))
            case "digest" => Some(AuthTypeCode("Digest"))
            case _        => None
          }
        case SecurityScheme.APIKey(keyName, APIKeyLocation.Header, _, _) =>
          Some(AuthTypeCode(s"Custom:$keyName"))
        case _                                                           => None
      }
    }
  }
}
