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

import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption._
import java.nio.file._

object CodeGen {

  private val EndpointImports: List[Code.Import] = List(
    Code.Import("zio.blocks.endpoint.*"),
    Code.Import("zio.blocks.schema.*"),
    Code.Import("zio.http.{Method, Status}"),
  )

  /**
   * Writes rendered files under `basePath`. Generated sources are emitted
   * without invoking an external formatter.
   */
  def writeFiles(files: Code.Files, basePath: Path, basePackage: String): Iterable[Path] = {
    val rendered =
      renderedFiles(files, basePackage).map { case (relativePath, content) =>
        relativePath -> content
      }

    rendered.map { case (relativePath, rawContent) =>
      val filePath = Paths.get(basePath.toString, relativePath)
      Files.createDirectories(filePath.getParent)
      Files.write(filePath, rawContent.getBytes(StandardCharsets.UTF_8), CREATE, TRUNCATE_EXISTING)
      filePath
    }
  }

  /**
   * Renders all files to a map keyed by their slash-separated relative path.
   */
  def renderedFiles(files: Code.Files, basePackage: String): Map[String, String] =
    files.files.map { file =>
      file.path.mkString("/") -> renderFile(file, basePackage)
    }.toMap

  /** Renders a single `Code.File` with the given base package prefix. */
  def renderFile(file: Code.File, basePackage: String): String = {
    val packageParts            = (splitPackage(basePackage) ++ file.pkgPath).filter(_.nonEmpty).distinct
    val (childImports, content) = renderChildren(file, basePackage)

    val allImports      = (file.imports ++ childImports).distinct
    val renderedImports = sortImports(allImports.map(renderImport(basePackage)))

    val header =
      (if (packageParts.nonEmpty) s"package ${packageParts.mkString(".")}\n\n" else "") +
        (if (renderedImports.nonEmpty) renderedImports.mkString("\n") + "\n\n" else "")
    header + content.stripTrailing() + "\n"
  }

  def render(basePackage: String)(structure: Code): (List[Code.Import], String) = structure match {
    case Code.Files(_) =>
      throw new Exception("Files should be rendered separately")

    case file: Code.File =>
      val (imports, content) = renderChildren(file, basePackage)
      (file.imports ++ imports, content)

    case Code.Import.Absolute(path) =>
      Nil -> s"import $path"

    case Code.Import.FromBase(path) =>
      Nil -> renderImport(basePackage)(Code.Import.FromBase(path))

    case obj: Code.Object =>
      renderObject(basePackage, obj)

    case cc: Code.CaseClass =>
      renderCaseClass(basePackage, cc, Nil)

    case en: Code.Enum =>
      renderEnum(basePackage, en)

    case col: Code.Collection =>
      renderType(col)

    case field: Code.Field =>
      val (imports, tpe)        = renderType(field.fieldType)
      val (annImports, annText) = renderAnnotations(field.annotations)
      val line                  = if (tpe.isEmpty) field.name else s"${field.name}: $tpe"
      (imports ++ annImports) -> (if (annText.isEmpty) line else s"$annText\n$line")

    case Code.Primitive.ScalaBoolean   => Nil                                              -> "Boolean"
    case Code.Primitive.ScalaByte      => Nil                                              -> "Byte"
    case Code.Primitive.ScalaChar      => Nil                                              -> "Char"
    case Code.Primitive.ScalaDouble    => Nil                                              -> "Double"
    case Code.Primitive.ScalaFloat     => Nil                                              -> "Float"
    case Code.Primitive.ScalaInt       => Nil                                              -> "Int"
    case Code.Primitive.ScalaLong      => Nil                                              -> "Long"
    case Code.Primitive.ScalaShort     => Nil                                              -> "Short"
    case Code.Primitive.ScalaString    => Nil                                              -> "String"
    case Code.Primitive.ScalaUnit      => Nil                                              -> "Unit"
    case Code.Primitive.ScalaUUID      => List(Code.Import("java.util.UUID"))              -> "UUID"
    case Code.Primitive.ScalaLocalDate => List(Code.Import("java.time.LocalDate"))         -> "LocalDate"
    case Code.Primitive.ScalaInstant   => List(Code.Import("java.time.Instant"))           -> "Instant"
    case Code.Primitive.ScalaTime      => List(Code.Import("java.time.LocalTime"))         -> "LocalTime"
    case Code.Primitive.ScalaDuration  => List(Code.Import("java.time.Duration"))          -> "Duration"
    case Code.ScalaType.Inferred       => Nil                                              -> ""
    case Code.TypeRef(name)            => Nil                                              -> name
    case Code.ScalaType.Unit           => Nil                                              -> "Unit"
    case Code.ScalaType.JsonAST        => List(Code.Import("zio.blocks.schema.json.Json")) -> "Json"
    case Code.ScalaType.Or(l, r)       =>
      val (il, ls) = renderType(l)
      val (ir, rs) = renderType(r)
      (il ++ ir) -> s"Either[$ls, $rs]"

    case endpoint: Code.EndpointCode =>
      renderEndpoint(basePackage, endpoint)

    case Code.Annotation(value, imports) =>
      imports -> value

    case Code.AuthTypeCode(value) =>
      Nil -> value
  }

  private def splitPackage(value: String): List[String] =
    value.split('.').toList.map(_.trim).filter(_.nonEmpty)

  private def renderImport(basePackage: String)(imprt: Code.Import): String = imprt match {
    case Code.Import.Absolute(path) => s"import $path"
    case Code.Import.FromBase(path) =>
      if (basePackage.isEmpty) s"import $path"
      else s"import $basePackage.$path"
  }

  private def sortImports(imports: List[String]): List[String] = {
    val distinct              = imports.distinct
    val (java, scala)         = distinct.partition(_.startsWith("import java."))
    val (other, scalaImports) = scala.partition(_.startsWith("import scala."))
    other.sorted ++ java.sorted ++ scalaImports.sorted
  }

  private def renderChildren(file: Code.File, basePackage: String): (List[Code.Import], String) = {
    val objResults   = file.objects.map(renderObject(basePackage, _))
    val ccResults    = file.caseClasses.map(renderCaseClass(basePackage, _, Nil))
    val enumResults  = file.enums.map(renderEnum(basePackage, _))
    val all          = objResults ++ ccResults ++ enumResults
    val imports      = all.flatMap(_._1)
    val contentParts = all.map(_._2).filter(_.nonEmpty)
    imports -> contentParts.mkString("\n\n")
  }

  private def renderAnnotations(annotations: List[Code.Annotation]): (List[Code.Import], String) =
    annotations match {
      case Nil      => Nil -> ""
      case nonEmpty =>
        val imports = nonEmpty.flatMap(_.imports)
        val text    = nonEmpty.map(_.value).mkString("\n")
        imports -> text
    }

  private def renderType(sType: Code.ScalaType): (List[Code.Import], String) = sType match {
    case Code.Collection.Seq(elementType, _) =>
      val (imports, tpe) = renderType(elementType)
      (Code.Import("zio.blocks.chunk.Chunk") :: imports) -> s"Chunk[$tpe]"

    case Code.Collection.Set(elementType, _) =>
      val (imports, tpe) = renderType(elementType)
      imports -> s"Set[$tpe]"

    case Code.Collection.Map(valueType, keysType) =>
      val (vImports, vType) = renderType(valueType)
      keysType match {
        case Some(keyType) =>
          val (kImports, kType) = renderType(keyType)
          (kImports ++ vImports).distinct -> s"Map[$kType, $vType]"
        case None          =>
          vImports -> s"Map[String, $vType]"
      }

    case Code.Collection.Opt(elementType) =>
      val (imports, tpe) = renderType(elementType)
      imports -> s"Option[$tpe]"

    case other =>
      render("")(other)
  }

  private def renderObject(basePackage: String, obj: Code.Object): (List[Code.Import], String) = {
    val endpointsImports = if (obj.endpoints.nonEmpty) EndpointImports else Nil
    val endpointResults  = obj.endpoints.toList.sortBy(_._1.name).map { case (field, endpoint) =>
      val (imports, content) = renderEndpoint(basePackage, endpoint)
      field.name -> (imports, content, endpoint.doc)
    }
    val nestedResults    = obj.objects.map(renderObject(basePackage, _)) ++
      obj.caseClasses.map(renderCaseClass(basePackage, _, Nil)) ++
      obj.enums.map(renderEnum(basePackage, _))

    val (schemaImports, schemaText) = obj.schema match {
      case None                                                   => Nil -> ""
      case Some(Code.Object.SchemaCode.DeriveSchemaGen)           =>
        List(Code.Import("zio.blocks.schema.Schema")) ->
          s"implicit val schema: Schema[${obj.name}] = Schema.derived"
      case Some(Code.Object.SchemaCode.AliasedNewtype(primitive)) =>
        List(Code.Import("zio.blocks.schema.Schema")) ->
          s"opaque type Type = $primitive\n  def apply(value: $primitive): Type = value\n  extension (value: Type) def value: $primitive = value\n  implicit val schema: Schema[Type] = Schema[String].transform(_ => value, _.value)"
    }

    val endpointText    = endpointResults.map { case (name, (_, content, doc)) =>
      val docText = doc.flatMap(renderDocComment).map(_ + "\n").getOrElse("")
      s"${docText}val $name =\n${indent(content, 2)}"
    }
    val allChildImports =
      (endpointsImports ++ endpointResults.flatMap(_._2._1) ++ nestedResults.flatMap(_._1)).distinct
    val extensionText   = obj.extensions match {
      case Nil => ""
      case xs  => xs.mkString(" extends ", " with ", "")
    }
    val bodyParts       =
      (if (schemaText.nonEmpty) List(schemaText) else Nil) ++
        endpointText ++
        nestedResults.map(_._2).filter(_.nonEmpty)

    val body =
      if (bodyParts.isEmpty) s"object ${obj.name}$extensionText {}"
      else
        s"object ${obj.name}$extensionText {\n" +
          indent(bodyParts.mkString("\n\n"), 2) +
          "\n}"
    (schemaImports ++ allChildImports) -> body
  }

  private def renderCaseClass(
    basePackage: String,
    cc: Code.CaseClass,
    extraMixins: List[String],
  ): (List[Code.Import], String) = {
    val fieldResults  = cc.fields.map { field =>
      val (imports, tpe)        = renderType(field.fieldType)
      val (annImports, annText) = renderAnnotations(field.annotations)
      (imports ++ annImports) -> renderCaseClassField(field.name, tpe, annText)
    }
    val fieldImports  = fieldResults.flatMap(_._1)
    val fieldText     = fieldResults.map(_._2)
    val mixins        = (cc.mixins ++ extraMixins).distinct
    val extendsText   = if (mixins.isEmpty) "" else mixins.mkString(" extends ", " with ", "")
    val fieldsBlock   =
      if (fieldText.isEmpty) "()"
      else "(\n" + indent(fieldText.mkString(",\n"), 2) + ",\n)"
    val caseClassText = s"case class ${cc.name}$fieldsBlock$extendsText"

    val (compImports, compText) = cc.companionObject match {
      case Some(comp)                       =>
        val (imports, content) = renderObject(basePackage, comp)
        imports -> ("\n\n" + content)
      case None if !cc.emitDefaultCompanion =>
        (Nil: List[Code.Import]) -> ""
      case None                             =>
        val imports = List(Code.Import("zio.blocks.schema.Schema"))
        imports -> s"\n\nobject ${cc.name} {\n  implicit val schema: Schema[${cc.name}] = Schema.derived\n}"
    }

    (fieldImports ++ compImports).distinct -> (caseClassText + compText)
  }

  private def renderCaseClassField(name: String, tpe: String, annText: String): String =
    if (annText.isEmpty) s"$name: $tpe"
    else annText + "\n" + s"$name: $tpe"

  private def renderEnum(basePackage: String, en: Code.Enum): (List[Code.Import], String) = {
    val discAnnotation =
      en.discriminator
        .filter(_ => !en.noDiscriminator)
        .map(name => s"""@Modifier.discriminator(${Code.Field.escapeScalaString(name)})\n""")
        .getOrElse("")
    val discImports    =
      if (discAnnotation.nonEmpty) List(Code.Import("zio.blocks.schema.Modifier")) else Nil

    val (memberImports, memberText) = en.abstractMembers.map { field =>
      val (imports, tpe)        = renderType(field.fieldType)
      val (annImports, annText) = renderAnnotations(field.annotations)
      val text                  = (if (annText.isEmpty) "" else annText + "\n") + s"def ${field.name}: $tpe"
      (imports ++ annImports) -> text
    }.unzip

    val traitBody =
      if (memberText.isEmpty) ""
      else " {\n" + indent(memberText.mkString("\n"), 2) + "\n}"
    val traitText = s"${discAnnotation}sealed trait ${en.name}$traitBody"

    val caseResults = en.cases.zipWithIndex.map { case (cc, index) =>
      val caseNameAnnotation = en.caseNames.lift(index).map { caseName =>
        Code.Annotation(
          s"@Modifier.rename(${Code.Field.escapeScalaString(caseName)})",
          List(Code.Import("zio.blocks.schema.Modifier")),
        )
      }
      val annotated          = caseNameAnnotation match {
        case Some(ann) => cc.copy(fields = cc.fields) // annotation handled separately below
        case None      => cc
      }
      val (imports, ccText)  = renderCaseClass(basePackage, cc, Nil)
      val annotationText     = caseNameAnnotation.map(ann => ann.value + "\n" + ccText).getOrElse(ccText)
      val annImports         = caseNameAnnotation.toList.flatMap(_.imports)
      (imports ++ annImports) -> annotationText
    }

    val schemaLine =
      if (en.schema) s"implicit val schema: Schema[${en.name}] = Schema.derived" else ""
    val objectBody =
      List(schemaLine).filter(_.nonEmpty) ++ caseResults.map(_._2)
    val objectText =
      if (objectBody.isEmpty) s"object ${en.name} {}"
      else s"object ${en.name} {\n" + indent(objectBody.mkString("\n"), 2) + "\n}"

    val allImports =
      (discImports ++ memberImports.flatten ++ caseResults.flatMap(_._1) ++
        (if (en.schema) List(Code.Import("zio.blocks.schema.Schema")) else Nil)).distinct
    allImports -> (traitText + "\n" + objectText)
  }

  private def renderEndpoint(basePackage: String, endpoint: Code.EndpointCode): (List[Code.Import], String) = {
    val (pathImports, pathExpr) = renderPath(endpoint.method, endpoint.pathPatternCode)

    val queryResults = endpoint.queryParamsCode.toList.sortBy(_.name).map { query =>
      val (imports, tpe) = codecTypeToScalaType(query.queryType)
      imports -> s""".query(${Code.Field.escapeScalaString(query.name)}, Schema[$tpe])"""
    }

    val headerResults = endpoint.headersCode.headers.sortBy(_.name).map { header =>
      Nil -> s""".header(${Code.Field.escapeScalaString(header.name)}, Schema[String])"""
    }

    val (inImports, inText) = renderInCode(endpoint.inCode)

    val outResults = endpoint.outCodes.sortBy(_.status.code).map { out =>
      val stream  = if (out.streaming) "Chunk[" else ""
      val end     = if (out.streaming) "]" else ""
      val tpe     = if (out.outType.trim.isEmpty) "Unit" else out.outType
      val imports =
        (if (out.streaming) List(Code.Import("zio.blocks.chunk.Chunk")) else Nil) ++
          List(Code.Import("zio.blocks.schema.Schema")) ++
          out.mediaType.toList.flatMap(_ => List(Code.Import("zio.blocks.mediatype.MediaType")))
      val media   = out.mediaType.flatMap(renderMediaTypeInline)
      val text    = (out.status.code, media) match {
        case (_, Some(mt)) => s""".out(Status.fromInt(${out.status.code}), $mt, Schema[$stream$tpe$end])"""
        case (_, None)     => s""".out(Status.fromInt(${out.status.code}), Schema[$stream$tpe$end])"""
      }
      imports -> text
    }

    val errorResults = endpoint.errorsCode.sortBy(_.status.code).map { err =>
      val stream  = if (err.streaming) "Chunk[" else ""
      val end     = if (err.streaming) "]" else ""
      val tpe     = if (err.outType.trim.isEmpty) "Unit" else err.outType
      val imports =
        (if (err.streaming) List(Code.Import("zio.blocks.chunk.Chunk")) else Nil) ++
          List(Code.Import("zio.blocks.schema.Schema")) ++
          err.mediaType.toList.flatMap(_ => List(Code.Import("zio.blocks.mediatype.MediaType")))
      val media   = err.mediaType.flatMap(renderMediaTypeInline)
      val text    = (err.status.code, media) match {
        case (_, Some(mt)) => s""".outError(Status.fromInt(${err.status.code}), $mt, Schema[$stream$tpe$end])"""
        case (_, None)     => s""".outError(Status.fromInt(${err.status.code}), Schema[$stream$tpe$end])"""
      }
      imports -> text
    }

    val authText = endpoint.authTypeCode.map(renderAuth).getOrElse("")

    val chain =
      (List(s"Endpoint($pathExpr)") ++
        queryResults.map(_._2) ++
        headerResults.map(_._2) ++
        (if (inText.nonEmpty) List(inText) else Nil) ++
        outResults.map(_._2) ++
        errorResults.map(_._2) ++
        (if (authText.nonEmpty) List(authText) else Nil)).mkString("\n")

    val content = chain
    val imports =
      (EndpointImports ++ pathImports ++ queryResults.flatMap(_._1) ++
        inImports ++ outResults.flatMap(_._1) ++ errorResults.flatMap(_._1)).distinct
    imports -> content
  }

  private def renderDocComment(raw: String): Option[String] = {
    val doc = raw.trim
    if (doc.isEmpty) None
    else {
      val lines = doc.split("\n", -1).toList
      Some(
        if (lines.length == 1) s"/** ${lines.head} */"
        else "/**\n" + lines.map(line => s" * $line").mkString("\n") + "\n */",
      )
    }
  }

  private def renderPath(method: zio.http.Method, path: Code.PathPatternCode): (List[Code.Import], String) = {
    val builder    = scala.collection.mutable.ListBuffer.empty[String]
    val literalRun = scala.collection.mutable.ListBuffer.empty[String]
    val importsBuf = scala.collection.mutable.ListBuffer.empty[Code.Import]

    def flushLiterals(): Unit = {
      if (literalRun.nonEmpty) {
        val joined = literalRun.mkString("/")
        builder += s"PathCodec(${Code.Field.escapeScalaString(joined)})"
        literalRun.clear()
      }
    }

    path.segments.foreach { segment =>
      segment.segmentType match {
        case Code.CodecType.Literal =>
          literalRun += segment.name
        case _                      =>
          flushLiterals()
          val (imports, expr) = renderSegment(segment)
          importsBuf ++= imports
          builder += expr
      }
    }
    flushLiterals()

    val exprs    = builder.toList
    val pathExpr =
      if (exprs.isEmpty) s"RoutePattern(Method.${method.toString})"
      else s"RoutePattern(Method.${method.toString}, ${exprs.mkString(" / ")})"
    importsBuf.toList.distinct -> pathExpr
  }

  private def renderSegment(segment: Code.PathSegmentCode): (List[Code.Import], String) = {
    val name = Code.Field.escapeScalaString(segment.name)
    segment.segmentType match {
      case Code.CodecType.Literal => Nil -> s"PathCodec.literal($name)"
      case Code.CodecType.Int     => Nil -> s"PathCodec.int($name)"
      case Code.CodecType.Long    => Nil -> s"PathCodec.long($name)"
      case Code.CodecType.Boolean => Nil -> s"PathCodec.bool($name)"
      case Code.CodecType.UUID    => Nil -> s"PathCodec.uuid($name)"
      case Code.CodecType.String  => Nil -> s"PathCodec.string($name)"
      case Code.CodecType.Instant | Code.CodecType.LocalDate | Code.CodecType.LocalTime | Code.CodecType.Duration =>
        Nil -> s"PathCodec.string($name)"
      case Code.CodecType.Aliased(underlying, _) => renderSegment(segment.copy(segmentType = underlying))
      case Code.CodecType.SeqOf(_, _)                                                                             =>
        throw new IllegalArgumentException(s"Collection path segments are not supported: ${segment.name}")
      case Code.CodecType.SetOf(_, _)                                                                             =>
        throw new IllegalArgumentException(s"Collection path segments are not supported: ${segment.name}")
    }
  }

  private def codecTypeToScalaType(codecType: Code.CodecType): (List[Code.Import], String) = codecType match {
    case Code.CodecType.Boolean                => Nil                                      -> "Boolean"
    case Code.CodecType.Int                    => Nil                                      -> "Int"
    case Code.CodecType.Long                   => Nil                                      -> "Long"
    case Code.CodecType.String                 => Nil                                      -> "String"
    case Code.CodecType.UUID                   => List(Code.Import("java.util.UUID"))      -> "UUID"
    case Code.CodecType.LocalDate              => List(Code.Import("java.time.LocalDate")) -> "LocalDate"
    case Code.CodecType.LocalTime              => List(Code.Import("java.time.LocalTime")) -> "LocalTime"
    case Code.CodecType.Instant                => List(Code.Import("java.time.Instant"))   -> "Instant"
    case Code.CodecType.Duration               => List(Code.Import("java.time.Duration"))  -> "Duration"
    case Code.CodecType.Literal                => Nil                                      -> "String"
    case Code.CodecType.Aliased(underlying, _) => codecTypeToScalaType(underlying)
    case Code.CodecType.SeqOf(elementType, _)  =>
      val (imports, tpe) = codecTypeToScalaType(elementType)
      (Code.Import("zio.blocks.chunk.Chunk") :: imports).distinct -> s"Chunk[$tpe]"
    case Code.CodecType.SetOf(elementType, _)  =>
      val (imports, tpe) = codecTypeToScalaType(elementType)
      imports -> s"Set[$tpe]"
  }

  private def renderMediaTypeInline(value: String): Option[String] = {
    val base = value.takeWhile(_ != ';').trim
    base.split("/", 2) match {
      case Array(main, sub) if main.nonEmpty && sub.nonEmpty =>
        Some(s"MediaType(${Code.Field.escapeScalaString(main.trim)}, ${Code.Field.escapeScalaString(sub.trim)})")
      case _                                                 => None
    }
  }

  private def renderInCode(inCode: Code.InCode): (List[Code.Import], String) = {
    val rawType = inCode.inType.trim
    if (rawType.isEmpty || rawType == "Unit") Nil -> ""
    else {
      val stream  = if (inCode.streaming) "Chunk[" else ""
      val end     = if (inCode.streaming) "]" else ""
      val imports =
        (if (inCode.streaming) List(Code.Import("zio.blocks.chunk.Chunk")) else Nil) ++
          List(Code.Import("zio.blocks.schema.Schema")) ++
          inCode.mediaType.toList.flatMap(_ => List(Code.Import("zio.blocks.mediatype.MediaType")))
      val media   = inCode.mediaType.flatMap(renderMediaTypeInline)
      val text    = media match {
        case Some(mt) => s".in($mt, Schema[$stream$rawType$end])"
        case None     => s".in(Schema[$stream$rawType$end])"
      }
      imports -> text
    }
  }

  private def renderAuth(auth: Code.AuthTypeCode): String = auth.authType match {
    case "Bearer"                             => ".auth(AuthType.Bearer)"
    case "Basic"                              => ".auth(AuthType.Basic)"
    case "Digest"                             => ".auth(AuthType.Digest)"
    case value if value.startsWith("Custom:") =>
      val header = value.stripPrefix("Custom:")
      s""".auth(AuthType.Custom(HttpCodec.requestHeader[String](${Code.Field.escapeScalaString(
          header,
        )}, Schema[String])))"""
    case _                                    => ""
  }

  private def indent(text: String, spaces: Int): String = {
    val pad = " " * spaces
    text.split("\n", -1).map(line => if (line.isEmpty) line else pad + line).mkString("\n")
  }
}
