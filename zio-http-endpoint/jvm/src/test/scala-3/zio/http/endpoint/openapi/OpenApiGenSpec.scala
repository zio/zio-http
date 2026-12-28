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
package zio.http.endpoint.openapi

import zio.test.*

import zio.blocks.chunk.Chunk
import zio.blocks.combinators.Eithers
import zio.blocks.docs.{Doc, Parser}
import zio.blocks.endpoint.{Alternator, AuthType, CodecKind, Endpoint, HttpCodec, PathCodec, RoutePattern}
import zio.blocks.mediatype.{MediaType => BlockMediaType}
import zio.blocks.openapi.*
import zio.blocks.schema.Schema
import zio.http.{Method, Status}
import zio.http.endpoint.Unused

object OpenApiGenSpec extends ZIOSpecDefault {

  final case class Pet(id: Int, name: String)
  object Pet {
    implicit val schema: Schema[Pet] = Schema.derived
  }

  final case class CreatePet(name: String)
  object CreatePet {
    implicit val schema: Schema[CreatePet] = Schema.derived
  }

  final case class ApiError(message: String)
  object ApiError {
    implicit val schema: Schema[ApiError] = Schema.derived
  }

  final case class UnusedInput(flag: Unused[Boolean], count: Unused[Int]) derives Schema

  private def docWith(text: String, metadata: Map[String, String] = Map.empty): Doc =
    Parser.parse(text).toOption.map(doc => Doc(doc.blocks, metadata)).getOrElse(Doc.empty)

  private def refName(schema: Option[ReferenceOr[SchemaObject]]): Option[String] =
    schema.flatMap {
      case ReferenceOr.Ref(reference) => Some(reference.`$ref`)
      case ReferenceOr.Value(_)       => None
    }

  private def contentRef(response: Response, mediaType: String): Option[String] =
    response.content.get(mediaType).flatMap(mediaType => refName(mediaType.schema))

  private val getPetRoute: RoutePattern[Int] =
    RoutePattern(Method.GET, PathCodec("pets") / PathCodec.int("id"), doc = docWith("Route for a pet"))

  private val optionalVerbose: HttpCodec[CodecKind.Request, Either[Boolean, Unit]] = {
    val eithers: Eithers.Eithers.WithOut[Boolean, Unit, Either[Boolean, Unit]] =
      Eithers.Eithers.eithers[Boolean, Unit]
    HttpCodec.Fallback(
      HttpCodec.query[Boolean]("verbose", Schema[Boolean]),
      HttpCodec.empty[CodecKind.Request],
      Alternator.fromEithers(eithers),
    )
  }

  private val getPetEndpoint =
    Endpoint(getPetRoute)
      .query("limit", Schema[Int])
      .in(optionalVerbose)
      .header("x-trace", Schema[String])
      .out(Schema[Pet])
      .outError(Status.NotFound, Schema[ApiError])
      .auth(AuthType.Bearer)
      .doc(
        docWith(
          "List pets",
          Map(
            "tags"        -> "pets, read",
            "operationId" -> "listPets",
            "summary"     -> "List pets",
          ),
        ),
      )

  private val createPetInput: HttpCodec[CodecKind.Request, CreatePet] =
    HttpCodec.requestBody(Schema[CreatePet], Chunk(BlockMediaType("text", "plain")))

  private val createPetEndpoint =
    Endpoint(RoutePattern(Method.POST, PathCodec("pets")))
      .in(createPetInput)
      .out(Status.Created, BlockMediaType("application", "json"), Schema[Pet], docWith("Created pet"))
      .outHeader("x-request-id", Schema[String])

  private def pathItem(api: OpenAPI, path: String): PathItem =
    api.paths.flatMap(_.paths.get(path)).get

  private def operation(api: OpenAPI, path: String, get: PathItem => Option[Operation]): Operation =
    get(pathItem(api, path)).get

  def spec = suite("OpenApiGen")(
    test("maps path/query/header params, body media types, statuses, errors, docs and auth") {
      val api         = OpenApiGen.fromEndpoints(getPetEndpoint, createPetEndpoint)
      val petItem     = pathItem(api, "/pets/{id}")
      val listOp      = petItem.get.get
      val createOp    = pathItem(api, "/pets").post.get
      val params      = listOp.parameters.collect { case ReferenceOr.Value(param) => param }
      val pathParam   = params.find(param => param.name == "id" && param.in == ParameterLocation.Path)
      val limit       = params.find(param => param.name == "limit" && param.in == ParameterLocation.Query)
      val verbose     = params.find(param => param.name == "verbose" && param.in == ParameterLocation.Query)
      val trace       = params.find(param => param.name == "x-trace" && param.in == ParameterLocation.Header)
      val responses   = listOp.responses.responses
      val ok          = responses.get("200").collect { case ReferenceOr.Value(response) => response }
      val notFound    = responses.get("404").collect { case ReferenceOr.Value(response) => response }
      val requestBody = createOp.requestBody.collect { case ReferenceOr.Value(body) => body }
      val created     = createOp.responses.responses.get("201").collect { case ReferenceOr.Value(response) => response }

      assertTrue(
        api.openapi == "3.1.0",
        api.info.title == OpenApiGen.DefaultTitle,
        api.info.version == OpenApiGen.DefaultVersion,
        listOp.operationId.contains("listPets"),
        listOp.tags == Chunk("pets", "read"),
        listOp.summary.exists(_.blocks.nonEmpty),
        listOp.description.exists(_.blocks.nonEmpty),
        listOp.security.length == 1,
        listOp.security.head.requirements.get("Bearer").contains(Chunk.empty[String]),
        pathParam.exists(_.required),
        pathParam
          .flatMap(_.schema.collect { case ReferenceOr.Value(schema) => schema.toJson.print })
          .exists(_.contains("\"type\":\"integer\"")),
        limit.exists(_.required),
        limit
          .flatMap(_.schema.collect { case ReferenceOr.Value(schema) => schema.toJson.print })
          .exists(_.contains("\"type\":\"integer\"")),
        verbose.exists(!_.required),
        verbose
          .flatMap(_.schema.collect { case ReferenceOr.Value(schema) => schema.toJson.print })
          .exists(_.contains("\"type\":\"boolean\"")),
        trace.exists(param => param.in == ParameterLocation.Header && param.required),
        listOp.requestBody.isEmpty,
        ok.exists(response => contentRef(response, "application/json").contains("#/components/schemas/Pet")),
        notFound.exists(response => contentRef(response, "application/json").contains("#/components/schemas/ApiError")),
        requestBody.exists(_.required),
        requestBody.exists(body =>
          refName(body.content.get("text/plain").flatMap(_.schema)).contains("#/components/schemas/CreatePet"),
        ),
        created.exists(response => contentRef(response, "application/json").contains("#/components/schemas/Pet")),
        created.exists(_.headers.contains("x-request-id")),
      )
    },
    test("emits schema refs whose definitions live in components.schemas") {
      val api            = OpenApiGen.fromEndpoints(getPetEndpoint, createPetEndpoint)
      val components     = api.components.get
      val securityScheme = components.securitySchemes.get("Bearer").collect {
        case ReferenceOr.Value(scheme: SecurityScheme.HTTP) => scheme
      }

      assertTrue(
        components.schemas.contains("Pet"),
        components.schemas.contains("CreatePet"),
        components.schemas.contains("ApiError"),
        !components.schemas.contains("String"),
        !components.schemas.contains("Int"),
        securityScheme.exists(_.scheme == "bearer"),
      )
    },
    test("supports multiple methods on one path and endpoints with no auth or body") {
      val api    = OpenApiGen.fromEndpoints(
        Endpoint(RoutePattern(Method.GET, PathCodec("items"))),
        Endpoint(RoutePattern(Method.POST, PathCodec("items"))),
      )
      val items  = pathItem(api, "/items")
      val getOp  = items.get.get
      val postOp = items.post.get

      assertTrue(
        items.get.isDefined,
        items.post.isDefined,
        getOp.security.isEmpty,
        getOp.requestBody.isEmpty,
        postOp.security.isEmpty,
        postOp.requestBody.isEmpty,
        getOp.responses.responses.get("200").exists {
          case ReferenceOr.Value(response) => response.content.isEmpty
          case _                           => false
        },
        postOp.responses.responses.get("200").exists {
          case ReferenceOr.Value(response) => response.content.isEmpty
          case _                           => false
        },
      )
    },
    test("maps custom API key security schemes and alternative auth schemes") {
      val apiKeyAuth   = AuthType.Custom(HttpCodec.requestHeader[String]("x-api-key", Schema[String]))
      val apiKeyApi    = OpenApiGen.fromEndpoints(
        Endpoint(RoutePattern(Method.GET, PathCodec("secure"))).auth(apiKeyAuth),
      )
      val apiKeyOp     = operation(apiKeyApi, "/secure", _.get)
      val apiKeyScheme = apiKeyApi.components.get.securitySchemes.get("x-api-key").collect {
        case ReferenceOr.Value(scheme: SecurityScheme.APIKey) => scheme
      }

      val alternativeAuth    = AuthType.Bearer | AuthType.Basic
      val alternativeApi     = OpenApiGen.fromEndpoints(
        Endpoint(RoutePattern(Method.GET, PathCodec("both"))).auth(alternativeAuth),
      )
      val alternativeOp      = operation(alternativeApi, "/both", _.get)
      val alternativeSchemes = alternativeApi.components.get.securitySchemes

      assertTrue(
        apiKeyOp.security.length == 1,
        apiKeyOp.security.head.requirements.get("x-api-key").contains(Chunk.empty[String]),
        apiKeyScheme.exists(scheme => scheme.name == "x-api-key" && scheme.in == APIKeyLocation.Header),
        apiKeyOp.responses.responses.contains("404"),
        alternativeOp.security.length == 2,
        alternativeSchemes.contains("Bearer"),
        alternativeSchemes.contains("Basic"),
      )
    },
    test("produces deterministic JSON independent of endpoint order and matches golden snapshot") {
      val health         = Endpoint(RoutePattern(Method.GET, PathCodec("health")))
      val list           = Endpoint(RoutePattern(Method.GET, PathCodec("pets") / PathCodec.int("id")))
        .query("limit", Schema[Int])
        .out(Schema[String])
      val first          = OpenApiGen.fromEndpoints(list, health)
      val second         = OpenApiGen.fromEndpoints(health, list)
      val json           = OpenApiGen.toJsonString(first)
      val json2          = OpenApiGen.toJsonString(second)
      val golden         = OpenApiGen.toJsonString(OpenApiGen.fromEndpoints(health))
      val custom         = OpenApiGen.fromEndpoints(List(list, health), "Custom API", "9.9.9")
      val expectedGolden =
        """{"openapi":"3.1.0","info":{"title":"ZIO HTTP API","version":"1.0.0"},"paths":{"/health":{"get":{"responses":{"200":{"description":"OK\n\n"}}}}},"components":{}}"""

      assertTrue(
        first == second,
        json == json2,
        golden == expectedGolden,
        OpenApiGen.toJson(first).print == json,
        first.toJsonString == json,
        custom.info.title == "Custom API",
        custom.info.version == "9.9.9",
        OpenApiGen.fromEndpoints(List(list, health)).info.title == OpenApiGen.DefaultTitle,
      )
    },
    test("Unused[Boolean] and Unused[Int] in one Input produce distinct schema components") {
      val unusedEndpoint = Endpoint(RoutePattern(Method.POST, PathCodec("unused")))
        .in(Schema[UnusedInput])
        .out(Schema[String])
      val boolEndpoint   = Endpoint(RoutePattern(Method.POST, PathCodec("unused-bool")))
        .in(Schema[Unused[Boolean]])
        .out(Schema[String])
      val intEndpoint    = Endpoint(RoutePattern(Method.POST, PathCodec("unused-int")))
        .in(Schema[Unused[Int]])
        .out(Schema[String])
      val api            = OpenApiGen.fromEndpoints(unusedEndpoint, boolEndpoint, intEndpoint)
      val schemas        = api.components.map(_.schemas.toList.toMap).getOrElse(Map.empty)
      val keys           = schemas.keys.toList
      val json           = OpenApiGen.toJsonString(api)
      val boolKey        = keys.find(_.contains("Unused[Boolean]"))
      val intKey         = keys.find(_.contains("Unused[Int]"))

      assertTrue(
        boolKey.isDefined,
        intKey.isDefined,
        boolKey != intKey,
        keys.exists(_.contains("UnusedInput")),
        json.contains("\"type\":\"boolean\""),
        json.contains("\"type\":\"integer\""),
      )
    },
  )
}
