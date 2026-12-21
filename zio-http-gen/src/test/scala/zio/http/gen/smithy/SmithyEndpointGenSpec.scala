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
package zio.http.gen.smithy

import scala.io.Source

import zio.Scope
import zio.test._

import zio.http.gen.openapi.Config.NormalizeFields
import zio.http.gen.scala.CodeGen

object SmithyEndpointGenSpec extends ZIOSpecDefault {

  private def resource(path: String): String = {
    val stream = getClass.getResourceAsStream(path)
    require(stream != null, s"Missing resource $path")
    try Source.fromInputStream(stream, "UTF-8").mkString
    finally stream.close()
  }

  private def render(idl: String, config: SmithyConfig = SmithyConfig.default): Map[String, String] =
    SmithyEndpointGen.fromString(idl, config) match {
      case Right(files) => CodeGen.renderedFiles(files, "test")
      case Left(error)  => throw new RuntimeException(error)
    }

  override def spec: Spec[TestEnvironment with Scope, Any] =
    suite("SmithyEndpointGen")(
      test("generates v4 endpoint and component code from the pet_store fixture") {
        val rendered  = render(resource("/smithy/pet_store.smithy"))
        val endpoints = rendered.getOrElse("Endpoints.scala", "")
        val pet       = rendered.getOrElse("component/Pet.scala", "")
        val getPetOut = rendered.getOrElse("component/GetPetOutput.scala", "")

        assertTrue(
          rendered.contains("component/Pet.scala"),
          rendered.contains("component/GetPetOutput.scala"),
          rendered.contains("Endpoints.scala"),
          endpoints.contains("package test"),
          endpoints.contains("import test.component._"),
          endpoints.contains("object Endpoints"),
          endpoints.contains("val getPet ="),
          endpoints.contains("""RoutePattern(Method.GET, PathCodec("pets") / PathCodec.string("petId"))"""),
          endpoints.contains(""".out(Status.fromInt(200), MediaType("application", "json"), Schema[GetPetOutput])"""),
          endpoints.contains("val createPet ="),
          endpoints.contains("""RoutePattern(Method.POST, PathCodec("pets"))"""),
          pet.contains("package test.component"),
          pet.contains("case class Pet("),
          pet.contains("name: String"),
          pet.contains("createdAt: Instant"),
          pet.contains("implicit val schema: Schema[Pet] = Schema.derived"),
          getPetOut.contains("pet: Pet"),
        )
      },
      test("renders structures, unions and enums from inline Smithy IDL") {
        val idl      =
          """$version: "2"
            |namespace example.api
            |
            |structure User {
            |    @required
            |    id: String
            |    name: String
            |}
            |
            |structure Card {
            |    number: String
            |}
            |
            |structure Cash {
            |    amount: Integer
            |}
            |
            |union PaymentMethod {
            |    card: Card
            |    cash: Cash
            |}
            |
            |enum Status {
            |    PENDING
            |    ACTIVE
            |}
            |""".stripMargin
        val rendered = render(idl, SmithyConfig.preserveFieldNames)
        assertTrue(
          rendered.contains("component/User.scala"),
          rendered.contains("component/PaymentMethod.scala"),
          rendered.getOrElse("component/User.scala", "").contains("case class User("),
          rendered.getOrElse("component/User.scala", "").contains("name: Option[String]"),
          rendered.getOrElse("component/PaymentMethod.scala", "").contains("sealed trait PaymentMethod"),
          rendered.getOrElse("component/PaymentMethod.scala", "").contains("case class Card("),
          rendered.getOrElse("component/PaymentMethod.scala", "").contains("extends PaymentMethod"),
          rendered.getOrElse("component/Status.scala", "").contains("sealed trait Status"),
          rendered.getOrElse("component/Status.scala", "").contains("PENDING"),
        )
      },
      test("normalizes field names and emits Modifier.rename annotations") {
        val idl      =
          """$version: "2"
            |namespace example.api
            |
            |structure UserProfile {
            |    @required
            |    user_id: String
            |    first_name: String
            |}""".stripMargin
        val rendered = render(idl, SmithyConfig.default)
        val code     = rendered("component/UserProfile.scala")
        assertTrue(
          code.contains("userId: String"),
          code.contains("firstName: Option[String]"),
          code.contains("""@Modifier.rename("user_id")"""),
          code.contains("""@Modifier.rename("first_name")"""),
          code.contains("import zio.blocks.schema.Modifier"),
        )
      },
      test("validates models by default and can disable validation") {
        val invalid     =
          """$version: "2"
            |namespace example.api
            |
            |structure User {
            |    profile: UndefinedType
            |}""".stripMargin
        val validated   = SmithyEndpointGen.fromString(invalid, SmithyConfig.default)
        val unvalidated = SmithyEndpointGen.fromString(invalid, SmithyConfig.fast)
        assertTrue(
          validated.isLeft,
          validated.swap.toOption.get.contains("validation failed"),
          unvalidated.isRight,
        )
      },
      test("matches golden fixtures for the pet_store Smithy model") {
        val rendered = render(resource("/smithy/pet_store.smithy"))
        val golden   = rendered.keys.map(path => path -> resource(s"/golden/smithy/$path")).toMap
        assertTrue(
          rendered.nonEmpty,
          rendered == golden,
        )
      },
      test("is deterministic and reports malformed IDL") {
        val idl       = resource("/smithy/order_service.smithy")
        val first     = render(idl)
        val second    = render(idl)
        val malformed = SmithyEndpointGen.fromString("@http(method: \"GET\"")
        assertTrue(
          first == second,
          malformed.isLeft,
        )
      },
      test("generates component schemas that compile against v4 blocks Schema") {
        val idl      =
          """$version: "2"
            |namespace example.api
            |
            |@http(method: "GET", uri: "/items/{id}")
            |operation GetItem {
            |    input: GetItemInput
            |    output: Item
            |}
            |
            |structure GetItemInput {
            |    @required
            |    @httpLabel
            |    id: Long
            |}
            |
            |structure Item {
            |    @required
            |    id: Long
            |    title: String
            |    tags: TagList
            |}
            |
            |list TagList {
            |    member: String
            |}""".stripMargin
        val rendered = render(idl, SmithyConfig.fast)
        assertTrue(
          rendered.exists(_._1.endsWith("Item.scala")),
          rendered.contains("Endpoints.scala"),
          rendered.getOrElse("component/Item.scala", "").contains("tags: Option[Chunk[String]]"),
          rendered.getOrElse("Endpoints.scala", "").contains("""PathCodec.long("id")"""),
        )
      },
      test("generateCompanionObjects=false omits Schema companions") {
        val idl      =
          """$version: "2"
            |namespace example.api
            |
            |structure User {
            |    @required
            |    id: String
            |}""".stripMargin
        val rendered = render(idl, SmithyConfig.fast.copy(generateCompanionObjects = false))
        val code     = rendered.getOrElse("component/User.scala", "")
        val withComp = render(idl, SmithyConfig.fast).getOrElse("component/User.scala", "")
        assertTrue(
          !code.contains("object User"),
          !code.contains("implicit val schema"),
          withComp.contains("object User"),
          withComp.contains("implicit val schema: Schema[User] = Schema.derived"),
        )
      },
      test("unwrapSingleMemberInputs replaces a single-member input wrapper with the member type") {
        val idl       =
          """$version: "2"
            |namespace example.api
            |
            |@http(method: "POST", uri: "/users")
            |operation CreateUser {
            |    input: CreateUserInput
            |    output: CreateUserOutput
            |}
            |
            |structure CreateUserInput {
            |    @required
            |    name: String
            |}
            |
            |structure CreateUserOutput {
            |    @required
            |    id: String
            |}""".stripMargin
        val wrapped   = render(idl, SmithyConfig.fast)
        val unwrapped = render(idl, SmithyConfig.fast.copy(unwrapSingleMemberInputs = true))
        assertTrue(
          wrapped.getOrElse("Endpoints.scala", "").contains("Schema[CreateUserInput]"),
          unwrapped.getOrElse("Endpoints.scala", "").contains("""Schema[String]"""),
          !unwrapped.getOrElse("Endpoints.scala", "").contains("Schema[CreateUserInput]"),
        )
      },
      test("generateEndpointsObject and endpointsObjectName control endpoint file layout") {
        val idl      =
          """$version: "2"
            |namespace example.api
            |
            |@http(method: "GET", uri: "/ping")
            |operation Ping {
            |    input: PingInput
            |    output: PingOutput
            |}
            |
            |structure PingInput {}
            |structure PingOutput {}""".stripMargin
        val named    = render(idl, SmithyConfig.fast.copy(endpointsObjectName = "ApiEndpoints"))
        val separate = render(idl, SmithyConfig.fast.copy(generateEndpointsObject = false))
        assertTrue(
          named.contains("ApiEndpoints.scala"),
          named.getOrElse("ApiEndpoints.scala", "").contains("object ApiEndpoints"),
          separate.contains("Ping.scala"),
          !separate.contains("Endpoints.scala"),
          separate.getOrElse("Ping.scala", "").contains("object Ping"),
        )
      },
      test("includeDocumentation=false omits operation Scaladoc") {
        val idl     = resource("/smithy/pet_store.smithy")
        val withDoc = render(idl, SmithyConfig.fast).getOrElse("Endpoints.scala", "")
        val noDoc   = render(idl, SmithyConfig.fast.copy(includeDocumentation = false)).getOrElse("Endpoints.scala", "")
        assertTrue(
          withDoc.contains("/** Get a pet by ID */"),
          !noDoc.contains("/**"),
        )
      },
      test("typeMapping overrides generated Scala types") {
        val idl      =
          """$version: "2"
            |namespace example.api
            |
            |structure Thing {
            |    @required
            |    id: CustomId
            |}
            |
            |string CustomId""".stripMargin
        val rendered = render(
          idl,
          SmithyConfig.fast.copy(typeMapping = Map("CustomId" -> "java.util.UUID")),
        )
        assertTrue(
          rendered.getOrElse("component/Thing.scala", "").contains("id: java.util.UUID"),
        )
      },
      test("writeFiles writes generated sources without a scalafmt parameter") {
        val idl     =
          """$version: "2"
            |namespace example.api
            |
            |structure User {
            |    @required
            |    id: String
            |}""".stripMargin
        val files   = SmithyEndpointGen.fromString(idl, SmithyConfig.fast).toOption.get
        val tempDir = java.nio.file.Files.createTempDirectory("smithy-gen-test")
        try {
          val written = CodeGen.writeFiles(files, tempDir, "test")
          val paths   = written.map(_.toString).toList
          val content = java.nio.file.Files.readString(tempDir.resolve("component/User.scala"))
          assertTrue(
            paths.exists(_.endsWith("component/User.scala")),
            content.contains("package test.component"),
            content.contains("case class User("),
          )
        } finally {
          java.nio.file.Files
            .walk(tempDir)
            .sorted(java.util.Comparator.reverseOrder())
            .forEach(p => java.nio.file.Files.deleteIfExists(p))
        }
      },
    )
}
