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

import scala.io.Source

import zio.Scope
import zio.test._

import zio.http.gen.openapi.Config.NormalizeFields
import zio.http.gen.scala.CodeGen

object EndpointGenSpec extends ZIOSpecDefault {

  private def resource(path: String): String = {
    val stream = getClass.getResourceAsStream(path)
    require(stream != null, s"Missing resource $path")
    try Source.fromInputStream(stream, "UTF-8").mkString
    finally stream.close()
  }

  private def render(json: String, config: Config = Config.default): Map[String, String] =
    EndpointGen.fromOpenAPI(json, config) match {
      case Right(files) => CodeGen.renderedFiles(files, "test")
      case Left(error)  => throw new RuntimeException(error)
    }

  override def spec: Spec[TestEnvironment with Scope, Any] =
    suite("openapi.EndpointGen")(
      test("parses invalid JSON and report a decode error") {
        val badJson   = EndpointGen.fromOpenAPI("{ definitely not json")
        val badDecode = EndpointGen.fromOpenAPI("""{"openapi":"3.1.0"}""")
        assertTrue(
          badJson.isLeft,
          badJson.swap.toOption.get.nonEmpty,
          badDecode.isLeft,
          badDecode.swap.toOption.get.nonEmpty,
        )
      },
      test("generates v4 blocks endpoints and component schemas from the petstore fixture") {
        val rendered = render(resource("/openapi/petstore_mini.json"))

        val expectedKeys = Set(
          "api/v1/pets/PetId.scala",
          "api/v1/Pets.scala",
          "component/ApiError.scala",
          "component/CreatePet.scala",
          "component/Pet.scala",
          "component/PetStatus.scala",
        )

        val pet    = rendered("component/Pet.scala")
        val petId  = rendered("api/v1/pets/PetId.scala")
        val pets   = rendered("api/v1/Pets.scala")
        val status = rendered("component/PetStatus.scala")

        assertTrue(
          rendered.keySet == expectedKeys,
          pet.contains("package test.component"),
          pet.contains("import zio.blocks.schema.*"),
          pet.contains("case class Pet("),
          pet.contains("id: Long"),
          pet.contains("name: String"),
          pet.contains("pet_age: Option[Int]"),
          pet.contains("status: PetStatus"),
          pet.contains("tags: Option[Chunk[String]]"),
          pet.contains("implicit val schema: Schema[Pet] = Schema.derived"),
          status.contains("sealed trait PetStatus"),
          status.contains("object PetStatus"),
          status.contains("""@Modifier.rename("available")"""),
          petId.contains("package test.api.v1.pets"),
          petId.contains("import test.component._"),
          petId.contains("object PetId"),
          petId.contains("val getPet ="),
          petId.contains(
            """RoutePattern(Method.GET, PathCodec("api/v1/pets") / PathCodec.int("petId"))""",
          ),
          petId.contains(""".query("limit", Schema[Int])"""),
          petId.contains(""".header("x-trace", Schema[String])"""),
          petId.contains(
            """.out(Status.fromInt(200), MediaType("application", "json"), Schema[Pet])""",
          ),
          petId.contains(
            """.outError(Status.fromInt(404), MediaType("application", "json"), Schema[ApiError])""",
          ),
          petId.contains(".auth(AuthType.Bearer)"),
          petId.contains("/** Get a pet */"),
          pets.contains("package test.api.v1"),
          pets.contains("val createPet ="),
          pets.contains("""RoutePattern(Method.POST, PathCodec("api/v1/pets"))"""),
          pets.contains(""".in(MediaType("application", "json"), Schema[CreatePet])"""),
          pets.contains(""".out(Status.fromInt(201), MediaType("application", "json"), Schema[Pet])"""),
        )
      },
      test("normalizes field names and preserves original names with Modifier.rename") {
        val config   = Config.default.copy(
          fieldNamesNormalization = NormalizeFields(enableAutomatic = true, manualOverrides = Map.empty),
        )
        val rendered = render(resource("/openapi/petstore_mini.json"), config)
        val pet      = rendered("component/Pet.scala")

        assertTrue(
          pet.contains("""@Modifier.rename("pet_age")"""),
          pet.contains("petAge: Option[Int]"),
          pet.contains("import zio.blocks.schema.Modifier"),
        )
      },
      test("handles inline object request/response schemas with nested case classes") {
        val rendered = render(resource("/inline_schema.json"))
        val endpoint = rendered("api/v1/Users.scala")

        assertTrue(
          rendered.contains("api/v1/Users.scala"),
          endpoint.contains("package test.api.v1"),
          endpoint.contains("object Users"),
          endpoint.contains("case class RequestBody("),
          endpoint.contains("case class Response200("),
          endpoint.contains("""RoutePattern(Method.POST, PathCodec("api/v1/users"))"""),
          endpoint.contains(""".in(MediaType("application", "json"), Schema[RequestBody])"""),
          endpoint.contains(""".out(Status.fromInt(200), MediaType("application", "json"), Schema[Response200])"""),
          endpoint.contains("implicit val schema: Schema[RequestBody] = Schema.derived"),
        )
      },
      test("matches golden fixtures for the petstore OpenAPI document") {
        val rendered = render(resource("/openapi/petstore_mini.json"))
        val golden   = rendered.keys.map(path => path -> resource(s"/golden/openapi/$path")).toMap
        assertTrue(
          rendered.nonEmpty,
          rendered == golden,
        )
      },
      test("is deterministic across repeated generation") {
        val json      = resource("/openapi/petstore_mini.json")
        val first     = render(json)
        val second    = render(json)
        val viaString = EndpointGen.generateString(json, Config.default, "test")
        assertTrue(
          first == second,
          viaString == Right(first),
        )
      },
      test("reports malformed OpenAPI constructs with descriptive errors") {
        val missingPathParam =
          """{
            |"openapi":"3.1.0",
            |"info":{"title":"Bad","version":"1"},
            |"paths":{"/pets/{id}":{"get":{"responses":{"200":{"description":"ok"}}}}}
            |}""".stripMargin
        val badRef           =
          """{
            |"openapi":"3.1.0",
            |"info":{"title":"Bad","version":"1"},
            |"paths":{"/pets":{"get":{"responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"$ref":"#/components/schemas/Missing"}}}}}}}}
            |}""".stripMargin

        val missing = EndpointGen.fromOpenAPI(missingPathParam)
        val refErr  = EndpointGen.fromOpenAPI(badRef)

        assertTrue(
          missing.isLeft,
          missing.swap.toOption.exists(_.contains("Path parameter 'id'")),
          refErr.isLeft,
          refErr.swap.toOption.exists(_.contains("Unsupported schema reference")),
        )
      },
      test("generates sealed-trait unions, merges allOf and resolves request body refs") {
        val json            =
          """{
            |"openapi":"3.1.0",
            |"info":{"title":"Unions","version":"1"},
            |"paths":{
            |  "/animals":{
            |    "get":{
            |      "operationId":"listAnimals",
            |      "responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"$ref":"#/components/schemas/Animal"}}}}}
            |    }
            |  },
            |  "/chained":{
            |    "post":{
            |      "operationId":"createChained",
            |      "requestBody":{"$ref":"#/components/requestBodies/ChainedBody"},
            |      "responses":{"204":{"description":"no content"}}
            |    }
            |  }
            |},
            |"components":{
            |  "schemas":{
            |    "Cat":{"type":"object","required":["meow"],"properties":{"meow":{"type":"string"}}},
            |    "Dog":{"type":"object","required":["bark"],"properties":{"bark":{"type":"integer","format":"int32"}}},
            |    "Animal":{"oneOf":[{"$ref":"#/components/schemas/Cat"},{"$ref":"#/components/schemas/Dog"}]},
            |    "Base":{"type":"object","required":["id"],"properties":{"id":{"type":"string"}}},
            |    "Chained":{"allOf":[{"$ref":"#/components/schemas/Base"},{"type":"object","required":["name"],"properties":{"name":{"type":"string"}}}]}
            |  },
            |  "requestBodies":{
            |    "ChainedBody":{"required":true,"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Chained"}}}}
            |  }
            |}
            |}""".stripMargin
        val rendered        = render(json)
        val animal          = rendered.getOrElse("component/Animal.scala", "")
        val chained         = rendered.getOrElse("component/Chained.scala", "")
        val chainedEndpoint = rendered.getOrElse("Chained.scala", "")
        val animals         = rendered.getOrElse("Animals.scala", "")

        assertTrue(
          !rendered.contains("component/Cat.scala"),
          !rendered.contains("component/Dog.scala"),
          animal.contains("sealed trait Animal"),
          animal.contains("case class Cat("),
          animal.contains("case class Dog("),
          animal.contains("meow: String"),
          animal.contains("bark: Int"),
          chained.contains("case class Chained("),
          chained.contains("id: String"),
          chained.contains("name: String"),
          chainedEndpoint.contains(""".in(MediaType("application", "json"), Schema[Chained])"""),
          chainedEndpoint.contains(""".out(Status.fromInt(204), Schema[Unit])"""),
          animals.contains(""".out(Status.fromInt(200), MediaType("application", "json"), Schema[Animal])"""),
        )
      },
      test("maps API key header security to custom blocks auth") {
        val json     =
          """{
            |"openapi":"3.1.0",
            |"info":{"title":"Secure","version":"1"},
            |"paths":{"/secure":{"get":{"operationId":"secure","responses":{"200":{"description":"ok"}},"security":[{"ApiKey":[]}]}}},
            |"components":{"securitySchemes":{"ApiKey":{"type":"apiKey","name":"X-API-Key","in":"header"}}}
            |}""".stripMargin
        val rendered = render(json)
        val secure   = rendered("Secure.scala")
        assertTrue(
          secure.contains(
            """.auth(AuthType.Custom(HttpCodec.requestHeader[String]("X-API-Key", Schema[String])))""",
          ),
        )
      },
      test("honors stringFormatTypes overrides and rejects blank entries") {
        val json   =
          """{
            |"openapi":"3.1.0",
            |"info":{"title":"Formats","version":"1"},
            |"paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok","content":{"application/json":{"schema":{"$ref":"#/components/schemas/Thing"}}}}}}}},
            |"components":{"schemas":{"Thing":{"type":"object","required":["id"],"properties":{"id":{"type":"string","format":"custom-id"}}}}}
            |}""".stripMargin
        val config = Config.default.copy(stringFormatTypes = Map("custom-id" -> "java.time.OffsetDateTime"))
        val thing  = render(json, config).getOrElse("component/Thing.scala", "")
        val blank  = EndpointGen.fromOpenAPI(json, Config.default.copy(stringFormatTypes = Map("custom-id" -> "  ")))
        assertTrue(
          thing.contains("id: java.time.OffsetDateTime"),
          blank.isLeft,
          blank.swap.toOption.exists(_.contains("stringFormatTypes")),
        )
      },
      test("rejects OpenAPI range response keys instead of silently dropping them") {
        def doc(key: String): String =
          s"""{
             |"openapi":"3.1.0",
             |"info":{"title":"Ranges","version":"1"},
             |"paths":{"/x":{"get":{"operationId":"x","responses":{"$key":{"description":"ok"}}}}}
             |}""".stripMargin
        val twoXX                    = EndpointGen.fromOpenAPI(doc("2XX"))
        val fourXX                   = EndpointGen.fromOpenAPI(doc("4XX"))
        assertTrue(
          twoXX.isLeft,
          twoXX.swap.toOption.exists(_.contains("range response key '2XX'")),
          fourXX.isLeft,
          fourXX.swap.toOption.exists(_.contains("range response key '4XX'")),
        )
      },
      test("maps OpenAPI default responses to the runtime default error status 400") {
        val json     =
          """{
            |"openapi":"3.1.0",
            |"info":{"title":"Default","version":"1"},
            |"paths":{"/x":{"get":{"operationId":"x","responses":{"200":{"description":"ok"},"default":{"description":"error","content":{"application/json":{"schema":{"type":"string"}}}}}}}}
            |}""".stripMargin
        val rendered = render(json)
        val endpoint = rendered.getOrElse("X.scala", "")
        assertTrue(
          endpoint.contains(""".outError(Status.fromInt(400), MediaType("application", "json"), Schema[String])"""),
          !endpoint.contains("""Status.fromInt(500)"""),
        )
      },
    )
}
