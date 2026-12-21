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

import scala.collection.mutable

import zio.blocks.endpoint.{PathCodec, RoutePattern}
import zio.blocks.openapi.OpenAPI
import zio.http.{Body, ContentType, Handler, Headers, Method, Response, Route, Routes, Status}

/**
 * Routes serving Swagger UI and the generated OpenAPI JSON documents.
 *
 * Mounting the routes at a base path serves the Swagger UI page at that path
 * and one JSON document per specification at
 * `"$basePath/<url-encoded title>.json"`, mirroring the zio-http 3 layout.
 * Multiple specifications are listed in the UI's `urls` array.
 *
 * {{{
 * val api    = OpenApiGen.fromEndpoints(getNote)
 * val routes = SwaggerUI.routes("/docs/openapi", api)
 * }}}
 */
object SwaggerUI {

  /** Default Swagger UI distribution version loaded from unpkg. */
  val DefaultSwaggerUIVersion: String = "5.10.3"

  /**
   * Default base path used by the overload that serves a single API at
   * `/swagger`.
   */
  val DefaultPath: String = "/swagger"

  /**
   * Serves Swagger UI at `path` and the JSON specifications at
   * `"$path/<url-encoded title>.json"`.
   */
  def routes(path: String, api: OpenAPI, apis: OpenAPI*): Routes[Any] =
    buildRoutes(normalizeBasePath(path), DefaultSwaggerUIVersion, api +: apis.toList)

  /**
   * Serves Swagger UI at `path` using Swagger UI `version`, and the JSON
   * specifications at `"$path/<url-encoded title>.json"`.
   */
  def routes(path: String, version: String, api: OpenAPI, apis: OpenAPI*): Routes[Any] =
    buildRoutes(normalizeBasePath(path), version, api +: apis.toList)

  /**
   * Serves Swagger UI at the path rendered by `path` and the JSON
   * specifications at `"$path/<url-encoded title>.json"`.
   */
  def routes(path: PathCodec[Unit], api: OpenAPI, apis: OpenAPI*): Routes[Any] =
    buildRoutes(normalizeBasePath(PathCodec.render(path)), DefaultSwaggerUIVersion, api +: apis.toList)

  /**
   * Serves Swagger UI at the path rendered by `path` and the JSON
   * specifications at `"$path/<url-encoded title>.json"`.
   */
  def routes(path: RoutePattern[Unit], api: OpenAPI, apis: OpenAPI*): Routes[Any] =
    buildRoutes(
      normalizeBasePath(PathCodec.render(path.pathCodec)),
      DefaultSwaggerUIVersion,
      api +: apis.toList,
    )

  /**
   * Serves Swagger UI at the path rendered by `path` using Swagger UI
   * `version`, and the JSON specifications at
   * `"$path/<url-encoded title>.json"`.
   */
  def routes(path: RoutePattern[Unit], version: String, api: OpenAPI, apis: OpenAPI*): Routes[Any] =
    buildRoutes(normalizeBasePath(PathCodec.render(path.pathCodec)), version, api +: apis.toList)

  /**
   * Serves Swagger UI at the path rendered by `path` using Swagger UI
   * `version`, and the JSON specifications at
   * `"$path/<url-encoded title>.json"`.
   */
  def routes(path: PathCodec[Unit], version: String, api: OpenAPI, apis: OpenAPI*): Routes[Any] =
    buildRoutes(normalizeBasePath(PathCodec.render(path)), version, api +: apis.toList)

  /**
   * Serves `api` (and any additional specifications) under [[DefaultPath]].
   */
  def routes(api: OpenAPI, apis: OpenAPI*): Routes[Any] =
    buildRoutes(normalizeBasePath(DefaultPath), DefaultSwaggerUIVersion, api +: apis.toList)

  private final case class SpecEntry(api: OpenAPI, path: String, title: String)

  private def buildRoutes(basePath: String, version: String, apis: List[OpenAPI]): Routes[Any] = {
    val entries    = specEntries(basePath, apis)
    val jsonRoutes = entries.map { entry =>
      val routePattern = RoutePattern(Method.GET, entry.path)
      Route(routePattern, Handler.succeed(Response.json(OpenApiGen.toJsonString(entry.api))))
    }
    val uiPath     = if (basePath.isEmpty) "/" else basePath
    val uiRoute    = Route(RoutePattern(Method.GET, uiPath), Handler.succeed(htmlResponse(basePath, version, entries)))
    Routes.fromIterable(jsonRoutes :+ uiRoute)
  }

  private def specEntries(basePath: String, apis: List[OpenAPI]): List[SpecEntry] = {
    val used = mutable.HashSet.empty[String]
    apis.map { api =>
      val title    = titleOf(api)
      val base     = percentEncode(title)
      var name     = base
      var index    = 2
      while (used.contains(name)) {
        name = s"$base-$index"
        index += 1
      }
      used.add(name)
      val jsonPath =
        if (basePath.isEmpty) s"/$name.json"
        else s"$basePath/$name.json"
      SpecEntry(api, jsonPath, title)
    }
  }

  private def htmlResponse(basePath: String, version: String, entries: List[SpecEntry]): Response = {
    val urls = entries.map { entry =>
      s"""{url: "${escapeJs(entry.path)}", name: "${escapeJs(entry.title)}"}"""
    }
      .mkString("[\n      ", ",\n      ", "\n    ]")
    val html =
      s"""<!DOCTYPE html>
         |<html>
         |<head>
         |  <meta charset="utf-8">
         |  <meta name="viewport" content="width=device-width, initial-scale=1">
         |  <meta name="description" content="SwaggerUI">
         |  <title>SwaggerUI</title>
         |  <link rel="stylesheet" href="https://unpkg.com/swagger-ui-dist@$version/swagger-ui.css">
         |  <link rel="icon" type="image/png" href="https://unpkg.com/swagger-ui-dist@$version/favicon-32x32.png">
         |</head>
         |<body>
         |  <div id="swagger-ui"></div>
         |  <script src="https://unpkg.com/swagger-ui-dist@$version/swagger-ui-bundle.js"></script>
         |  <script src="https://unpkg.com/swagger-ui-dist@$version/swagger-ui-standalone-preset.js"></script>
         |  <script>
         |    window.onload = () => {
         |      window.ui = SwaggerUIBundle({
         |        urls: $urls,
         |        dom_id: '#swagger-ui',
         |        presets: [
         |          SwaggerUIBundle.presets.apis,
         |          SwaggerUIStandalonePreset
         |        ],
         |        layout: "StandaloneLayout",
         |      });
         |    };
         |  </script>
         |</body>
         |</html>
         |""".stripMargin
    val body = Body.fromArray(html.getBytes("UTF-8"), ContentType.`text/html`)
    Response(Status.Ok, Headers("content-type" -> body.contentType.render), body)
  }

  private def normalizeBasePath(path: String): String = {
    val raw = Option(path).getOrElse("").trim
    if (raw.isEmpty || raw == "/") ""
    else {
      val withLeading = if (raw.startsWith("/")) raw else "/" + raw
      var end         = withLeading.length
      while (end > 1 && withLeading.charAt(end - 1) == '/') end -= 1
      withLeading.substring(0, end)
    }
  }

  private def titleOf(api: OpenAPI): String = {
    val title = Option(api.info.title).map(_.trim).getOrElse("")
    if (title.isEmpty) "OpenAPI" else title
  }

  private def percentEncode(value: String): String = {
    val bytes = value.getBytes("UTF-8")
    val out   = new StringBuilder(bytes.length * 3)
    bytes.foreach { byte =>
      val char = byte & 0xff
      if (char == ' ') out.append('+')
      else if (
        (char >= 'a' && char <= 'z') ||
        (char >= 'A' && char <= 'Z') ||
        (char >= '0' && char <= '9') ||
        char == '-' || char == '_' || char == '.' || char == '*'
      ) out.append(char.toChar)
      else {
        out.append('%')
        out.append(hex(char >> 4))
        out.append(hex(char & 0x0f))
      }
    }
    out.result()
  }

  private def hex(nibble: Int): Char =
    if (nibble < 10) ('0' + nibble).toChar
    else ('A' + (nibble - 10)).toChar

  /**
   * Escapes a value for embedding inside a double-quoted JavaScript string in
   * an HTML `<script>` block. In addition to JavaScript string escapes, `<`,
   * `>` and `&` are emitted as `\u003c` / `\u003e` / `\u0026` and the
   * JavaScript line separators U+2028/U+2029 are escaped, so a title or path
   * containing `</script>` cannot terminate the script element.
   */
  private def escapeJs(value: String): String = {
    val out = new StringBuilder(value.length)
    value.foreach {
      case '\\'     => out.append("\\\\")
      case '"'      => out.append("\\\"")
      case '\n'     => out.append("\\n")
      case '\r'     => out.append("\\r")
      case '\t'     => out.append("\\t")
      case '<'      => out.append("\\u003c")
      case '>'      => out.append("\\u003e")
      case '&'      => out.append("\\u0026")
      case '\u2028' => out.append("\\u2028")
      case '\u2029' => out.append("\\u2029")
      case c        => out.append(c)
    }
    out.result()
  }
}
