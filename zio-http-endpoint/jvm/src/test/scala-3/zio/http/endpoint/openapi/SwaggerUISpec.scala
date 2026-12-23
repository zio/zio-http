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

import zio.blocks.endpoint.{Endpoint, PathCodec, RoutePattern}
import zio.blocks.openapi.*
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json
import zio.http.{Body, Header, Headers, Method, Path, Request, Status, URL, Version}
import zio.http.endpoint.InProcessDispatcher

object SwaggerUISpec extends ZIOSpecDefault {

  final case class Greeting(message: String)
  object Greeting {
    implicit val schema: Schema[Greeting] = Schema.derived
  }

  private val endpoint =
    Endpoint(RoutePattern(Method.GET, PathCodec("hello")))
      .query("name", Schema[String])
      .out(Schema[Greeting])

  private val api = OpenApiGen.fromEndpoints("Swagger Test API", "1.0.0", endpoint)

  private def get(path: String): Request =
    Request(
      method = Method.GET,
      url = URL.fromPath(Path(path)),
      headers = Headers.empty,
      body = Body.empty,
      version = Version.`HTTP/1.1`,
    )

  private def routeFor(routes: zio.http.Routes[Any], path: String) =
    routes.routes.find(_.pattern.matches(Method.GET, Path(path))).get

  private def decodeOpenApi(text: String): Either[String, OpenAPI] =
    Json.parse(text).left.map(_.getMessage).flatMap { json =>
      try Right(OpenAPICodec.openAPICodec.decodeValue(json))
      catch { case error: Throwable => Left(error.getMessage) }
    }

  def spec = suite("SwaggerUI")(
    test("serves an HTML Swagger UI page at the base path") {
      val routes   = SwaggerUI.routes("/docs/openapi", api)
      val response = InProcessDispatcher.dispatch(routeFor(routes, "/docs/openapi"), get("/docs/openapi"))
      val html     = response.body.text

      assertTrue(
        response.status == Status.Ok,
        response.contentType.mediaType.fullType == "text/html",
        response.header(Header.ContentType).exists(_.value.mediaType.fullType == "text/html"),
        html.contains("https://unpkg.com/swagger-ui-dist@5.10.3/swagger-ui-bundle.js"),
        html.contains("https://unpkg.com/swagger-ui-dist@5.10.3/swagger-ui.css"),
        html.contains("SwaggerUIBundle"),
        html.contains("/docs/openapi/Swagger+Test+API.json"),
        html.contains("Swagger Test API"),
      )
    },
    test("serves valid OpenAPI JSON at the per-title path") {
      val routes   = SwaggerUI.routes("/docs/openapi", api)
      val jsonPath = "/docs/openapi/Swagger+Test+API.json"
      val response = InProcessDispatcher.dispatch(routeFor(routes, jsonPath), get(jsonPath))
      val text     = response.body.text
      val decoded  = decodeOpenApi(text)

      assertTrue(
        response.status == Status.Ok,
        response.contentType.mediaType.fullType == "application/json",
        response.header(Header.ContentType).exists(_.value.mediaType.fullType == "application/json"),
        text.contains("\"openapi\":\"3.1.0\""),
        decoded.isRight,
        decoded.exists(_.info.title == "Swagger Test API"),
        decoded.exists(_.paths.exists(_.paths.contains("/hello"))),
        decoded.exists(
          _.paths.flatMap(_.paths.get("/hello")).flatMap(_.get).exists(_.responses.responses.contains("200")),
        ),
      )
    },
    test("supports multiple specifications with per-title JSON routes") {
      val secondApi  = OpenApiGen.fromEndpoints("Second API", "2.0.0", endpoint)
      val routes     = SwaggerUI.routes(PathCodec("docs/openapi"), api, secondApi)
      val firstPath  = "/docs/openapi/Swagger+Test+API.json"
      val secondPath = "/docs/openapi/Second+API.json"
      val ui         = InProcessDispatcher.dispatch(routeFor(routes, "/docs/openapi"), get("/docs/openapi"))
      val first      = InProcessDispatcher.dispatch(routeFor(routes, firstPath), get(firstPath))
      val second     = InProcessDispatcher.dispatch(routeFor(routes, secondPath), get(secondPath))

      assertTrue(
        routes.size == 3,
        ui.body.text.contains(firstPath),
        ui.body.text.contains(secondPath),
        ui.body.text.contains("Second API"),
        first.status == Status.Ok,
        second.status == Status.Ok,
        decodeOpenApi(first.body.text).exists(_.info.title == "Swagger Test API"),
        decodeOpenApi(second.body.text).exists(_.info.title == "Second API"),
      )
    },
    test("escapes script-breaking sequences in embedded titles and paths") {
      val evilTitle  = "Evil </script><script>alert(1)</script> & <b>"
      val evilApi    = OpenApiGen.fromEndpoints(evilTitle, "1.0.0", endpoint)
      val evilPath   = "/docs</script><script>alert(2)</script>"
      val routes     = SwaggerUI.routes(evilPath, evilApi)
      val ui         = InProcessDispatcher.dispatch(routeFor(routes, evilPath), get(evilPath))
      val html       = ui.body.text
      val scriptBody = html.split("<script>", 2).lift(1).getOrElse("")

      assertTrue(
        ui.status == Status.Ok,
        !html.contains("</script><script>alert"),
        !scriptBody.contains("<script>alert"),
        !scriptBody.contains("<b>"),
        html.contains("\\u003c/script\\u003e\\u003cscript\\u003ealert(1)\\u003c/script\\u003e"),
        html.contains("\\u0026"),
        html.contains("\\u003c/script\\u003e\\u003cscript\\u003ealert(2)"),
      )
    },
  )
}
