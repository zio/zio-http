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

sealed trait Protobuf

object Protobuf {

  final case class File(
    name: String,
    pkgPath: List[String],
    dependencies: List[String],
    services: List[Service],
    messages: List[Message] = Nil,
    enums: List[EnumDef] = Nil,
  ) extends Protobuf

  final case class Message(
    name: String,
    fields: List[Field] = Nil,
    nestedMessages: List[Message] = Nil,
    nestedEnums: List[EnumDef] = Nil,
  ) extends Protobuf

  final case class Field(
    name: String,
    number: Int,
    fieldType: String,
    repeated: Boolean = false,
    optional: Boolean = false,
    mapKey: Option[String] = None,
    mapValue: Option[String] = None,
  ) extends Protobuf

  final case class EnumDef(name: String, values: List[(String, Int)]) extends Protobuf

  final case class Service(name: String, methods: List[Method]) extends Protobuf

  final case class Method(
    name: String,
    inputType: String,
    outputType: String,
    clientStreaming: Boolean,
    serverStreaming: Boolean,
  ) extends Protobuf

  object Parser {

    private final class ParseFailure(val message: String) extends RuntimeException(message)

    /** Parses a single .proto source string into a `Protobuf.File`. */
    def parse(input: String, fileName: String = "service.proto"): Either[String, File] = {
      try Right(new ParserState(tokenize(input)).parseFile(fileName))
      catch {
        case failure: ParseFailure => Left(s"Failed to parse proto '$fileName': ${failure.message}")
        case error: Throwable      =>
          Left(s"Failed to parse proto '$fileName': ${Option(error.getMessage).getOrElse(error.toString)}")
      }
    }

    private def tokenize(input: String): Vector[String] = {
      val builder = Vector.newBuilder[String]
      var i       = 0
      val n       = input.length
      while (i < n) {
        val c = input.charAt(i)
        if (c.isWhitespace) i += 1
        else if (c == '/' && i + 1 < n && input.charAt(i + 1) == '/') {
          i += 2
          while (i < n && input.charAt(i) != '\n') i += 1
        } else if (c == '/' && i + 1 < n && input.charAt(i + 1) == '*') {
          i += 2
          while (i + 1 < n && !(input.charAt(i) == '*' && input.charAt(i + 1) == '/')) i += 1
          i = math.min(n, i + 2)
        } else if (c == '"' || c == '\'') {
          val quote = c
          val sb    = new StringBuilder
          sb += c
          i += 1
          while (i < n && input.charAt(i) != quote) {
            if (input.charAt(i) == '\\' && i + 1 < n) {
              sb += input.charAt(i)
              sb += input.charAt(i + 1)
              i += 2
            } else {
              sb += input.charAt(i)
              i += 1
            }
          }
          if (i < n) {
            sb += input.charAt(i)
            i += 1
          }
          builder += sb.result()
        } else if (c.isLetter || c == '_') {
          val start = i
          i += 1
          while (i < n && (input.charAt(i).isLetterOrDigit || input.charAt(i) == '_')) i += 1
          builder += input.substring(start, i)
        } else if (c.isDigit || (c == '-' && i + 1 < n && input.charAt(i + 1).isDigit)) {
          val start = i
          i += 1
          while (i < n && (input.charAt(i).isLetterOrDigit || input.charAt(i) == '.' || input.charAt(i) == 'x')) {
            i += 1
          }
          builder += input.substring(start, i)
        } else {
          builder += c.toString
          i += 1
        }
      }
      builder.result()
    }

    private final class ParserState(tokens: Vector[String]) {
      private var pos = 0

      private def peek: Option[String]              = tokens.lift(pos)
      private def next(): String                    =
        tokens.lift(pos) match {
          case Some(token) =>
            pos += 1
            token
          case None        => throw new ParseFailure("unexpected end of input")
        }
      private def expect(expected: String): Unit    =
        peek match {
          case Some(token) if token == expected => pos += 1
          case Some(other) => throw new ParseFailure(s"expected '$expected' but found '$other' at token $pos")
          case None        => throw new ParseFailure(s"expected '$expected' but reached end of input")
        }
      private def consumeIf(token: String): Boolean =
        if (peek.contains(token)) {
          pos += 1
          true
        } else false

      private def identifier(): String = {
        val token = next()
        if (
          token.nonEmpty && (token.head.isLetter || token.head == '_') &&
          token.forall(ch => ch.isLetterOrDigit || ch == '_')
        ) token
        else throw new ParseFailure(s"expected identifier but found '$token' at token $pos")
      }

      private def dottedIdentifier(): String = {
        val sb = new StringBuilder
        if (consumeIf(".")) sb += '.'
        sb ++= identifier()
        while (peek.contains(".")) {
          pos += 1
          sb += '.'
          sb ++= identifier()
        }
        sb.result()
      }

      private def skipStatement(): Unit = {
        var depth = 0
        var done  = false
        while (!done && peek.nonEmpty) {
          val token = next()
          token match {
            case "{"               => depth += 1
            case "}" if depth == 0 => pos -= 1; done = true
            case "}"               => depth -= 1; if (depth == 0) done = true
            case ";" if depth == 0 => done = true
            case _                 => ()
          }
        }
      }

      private def skipBlock(): Unit = {
        expect("{")
        var depth = 1
        while (depth > 0) {
          val token = next()
          if (token == "{") depth += 1
          else if (token == "}") depth -= 1
        }
      }

      private def skipBracketOptions(): Unit = {
        if (consumeIf("[")) {
          var depth = 1
          while (depth > 0) {
            val token = next()
            if (token == "[") depth += 1
            else if (token == "]") depth -= 1
          }
        }
      }

      def parseFile(fileName: String): File = {
        var pkgPath: List[String] = Nil
        var deps: List[String]    = Nil
        val messages              = scala.collection.mutable.ListBuffer.empty[Message]
        val enums                 = scala.collection.mutable.ListBuffer.empty[EnumDef]
        val services              = scala.collection.mutable.ListBuffer.empty[Service]

        while (peek.nonEmpty) {
          next() match {
            case "syntax"  =>
              skipStatement()
            case "package" =>
              val pkg = dottedIdentifier()
              pkgPath = pkg.split('.').toList.filter(_.nonEmpty)
              consumeIf(";")
            case "import"  =>
              consumeIf("public")
              consumeIf("weak")
              val raw = next()
              deps = deps :+ raw.stripPrefix("\"").stripSuffix("\"").stripPrefix("'").stripSuffix("'")
              skipStatement()
            case "option"  =>
              skipStatement()
            case "message" =>
              messages += parseMessage()
            case "enum"    =>
              enums += parseEnum()
            case "service" =>
              services += parseService()
            case "extend"  =>
              skipBlock()
            case ";"       => ()
            case other     => throw new ParseFailure(s"unexpected token '$other' at top level")
          }
        }

        val fileBase = fileName.split('/').lastOption.getOrElse(fileName).stripSuffix(".proto")
        File(
          name = fileBase,
          pkgPath = pkgPath,
          dependencies = deps,
          services = services.toList,
          messages = messages.toList,
          enums = enums.toList,
        )
      }

      private def parseMessage(): Message = {
        val name        = identifier()
        expect("{")
        val fields      = scala.collection.mutable.ListBuffer.empty[Field]
        val nestedMsgs  = scala.collection.mutable.ListBuffer.empty[Message]
        val nestedEnums = scala.collection.mutable.ListBuffer.empty[EnumDef]
        while (peek.nonEmpty && !peek.contains("}")) {
          next() match {
            case "message"    => nestedMsgs += parseMessage()
            case "enum"       => nestedEnums += parseEnum()
            case "oneof"      =>
              identifier()
              expect("{")
              while (peek.nonEmpty && !peek.contains("}")) {
                if (peek.contains("option")) {
                  next()
                  skipStatement()
                } else {
                  fields += parseField(forceOptional = true)
                }
              }
              expect("}")
            case "option"     => skipStatement()
            case "reserved"   => skipStatement()
            case "extensions" => skipStatement()
            case ";"          => ()
            case "map"        => fields += parseMapField()
            case "}"          => pos -= 1
            case _            =>
              pos -= 1
              fields += parseField(forceOptional = false)
          }
        }
        expect("}")
        Message(name, fields.toList, nestedMsgs.toList, nestedEnums.toList)
      }

      private def parseMapField(): Field = {
        expect("<")
        val keyType   = dottedIdentifier()
        expect(",")
        val valueType = dottedIdentifier()
        expect(">")
        val fieldName = identifier()
        expect("=")
        val number    = parseInt(next())
        skipBracketOptions()
        consumeIf(";")
        Field(fieldName, number, "map", mapKey = Some(keyType), mapValue = Some(valueType))
      }

      private def parseField(forceOptional: Boolean): Field = {
        val label     = peek match {
          case Some("repeated") => next(); Some("repeated")
          case Some("optional") => next(); Some("optional")
          case Some("required") => next(); Some("required")
          case _                => None
        }
        val fieldType = dottedIdentifier()
        val fieldName = identifier()
        expect("=")
        val number    = parseInt(next())
        skipBracketOptions()
        if (!consumeIf(";") && !peek.contains("}"))
          throw new ParseFailure(s"expected ';' after field '$fieldName'")
        Field(
          name = fieldName,
          number = number,
          fieldType = fieldType,
          repeated = label.contains("repeated"),
          optional = forceOptional || label.contains("optional"),
        )
      }

      private def parseEnum(): EnumDef = {
        val name   = identifier()
        expect("{")
        val values = scala.collection.mutable.ListBuffer.empty[(String, Int)]
        while (peek.nonEmpty && !peek.contains("}")) {
          next() match {
            case "}"        => pos -= 1
            case "option"   => skipStatement()
            case "reserved" => skipStatement()
            case ";"        => ()
            case member     =>
              expect("=")
              val number = parseInt(next())
              skipBracketOptions()
              consumeIf(";")
              values += (member -> number)
          }
        }
        expect("}")
        EnumDef(name, values.toList)
      }

      private def parseService(): Service = {
        val name    = identifier()
        expect("{")
        val methods = scala.collection.mutable.ListBuffer.empty[Method]
        while (peek.nonEmpty && !peek.contains("}")) {
          next() match {
            case "rpc"    =>
              val methodName      = identifier()
              expect("(")
              val clientStreaming = consumeIf("stream")
              val inputType       = dottedIdentifier()
              expect(")")
              expect("returns")
              expect("(")
              val serverStreaming = consumeIf("stream")
              val outputType      = dottedIdentifier()
              expect(")")
              if (peek.contains("{")) skipBlock()
              else consumeIf(";")
              methods += Method(methodName, inputType, outputType, clientStreaming, serverStreaming)
            case "option" => skipStatement()
            case ";"      => ()
            case "}"      => pos -= 1
            case other    => throw new ParseFailure(s"unexpected token '$other' in service $name")
          }
        }
        expect("}")
        Service(name, methods.toList)
      }

      private def parseInt(token: String): Int = {
        try {
          if (token.startsWith("0x") || token.startsWith("0X")) Integer.parseInt(token.substring(2), 16)
          else token.toInt
        } catch {
          case _: NumberFormatException => throw new ParseFailure(s"invalid field number '$token'")
        }
      }
    }
  }
}
