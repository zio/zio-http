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
package zio.http.endpoint

import zio.test.*
import zio.http.testkit.InProcessDispatcher

import zio.blocks.chunk.Chunk
import zio.blocks.combinators.{Eithers, Tuples}
import zio.blocks.docs.Doc
import zio.blocks.endpoint.{Alternator, AuthType, CodecKind, Endpoint, HttpCodec, RoutePattern}
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.Schema
import zio.http.{Body, Client, ContentType, Headers, Method, Path, Request, Response, Status, URL, Version}

object EndpointStatusMediaSpec extends ZIOSpecDefault {

  private def appendUnit[A]: Tuples.Tuples.WithOut[A, Unit, A] =
    new Tuples.Tuples[A, Unit] {
      type Out = A
      def combine(left: A, right: Unit): A = left
      def separate(out: A): (A, Unit)      = (out, ())
    }

  private def withStatus[A](
    body: HttpCodec[CodecKind.Response, A],
    status: Status,
  ): HttpCodec[CodecKind.Response, A] =
    body.++[Unit, A](HttpCodec.status(status))(appendUnit[A])

  private def eitherEithers[L, R]: Eithers.Eithers.WithOut[L, R, Either[L, R]] =
    new Eithers.Eithers[L, R] {
      type Out = Either[L, R]
      def combine(either: Either[L, R]): Out = either
      def separate(out: Out): Either[L, R]   = out
    }

  private val jsonMediaType    = MediaType("application", "json")
  private val problemMediaType = MediaType("application", "problem+json")
  private val textMediaType    = MediaType("text", "plain")
  private val vendorMediaType  = MediaType("application", "vnd.api+json")
  private val reqMediaType     = MediaType("application", "vnd.request+json")

  private val statusEndpoint: Endpoint[Unit, Int, String, Int, AuthType.None.type] = {
    val route      = RoutePattern(Method.POST, Path.root / "status")
    val inputCodec = HttpCodec.requestBody(Schema[Int])
    val errorCodec = withStatus(HttpCodec.responseBody(Schema[String]), Status.NotFound)
    val outCodec   = withStatus(HttpCodec.responseBody(Schema[Int]), Status.Created)
    Endpoint(route, inputCodec, errorCodec, outCodec, AuthType.None, Doc.empty)
  }

  private val statusRoute = statusEndpoint.implement[EndpointResultHandler.Id] { (n: Int) =>
    if (n < 0) "negative" else n * 2
  }

  private val mediaEndpoint: Endpoint[Unit, Int, String, Int, AuthType.None.type] = {
    val route      = RoutePattern(Method.POST, Path.root / "media")
    val inputCodec = HttpCodec.requestBody(Schema[Int], Chunk(reqMediaType, jsonMediaType))
    val errorCodec = withStatus(
      HttpCodec.responseBody(Schema[String], Chunk(problemMediaType)),
      Status.NotFound,
    )
    val outCodec   = withStatus(
      HttpCodec.responseBody(Schema[Int], Chunk(jsonMediaType, problemMediaType, textMediaType)),
      Status.Created,
    )
    Endpoint(route, inputCodec, errorCodec, outCodec, AuthType.None, Doc.empty)
  }

  private val mediaRoute = mediaEndpoint.implement[EndpointResultHandler.Id] { (n: Int) =>
    if (n < 0) "negative" else n * 2
  }

  private val jsonInputEndpoint: Endpoint[Unit, String, Int, String, AuthType.None.type] = {
    val route      = RoutePattern(Method.POST, Path.root / "json")
    val inputCodec = HttpCodec.requestBody(Schema[String], Chunk(jsonMediaType))
    val errorCodec = HttpCodec.responseBody(Schema[Int])
    val outCodec   = HttpCodec.responseBody(Schema[String])
    Endpoint(route, inputCodec, errorCodec, outCodec, AuthType.None, Doc.empty)
  }

  private def requestWithBody(
    path: Path,
    body: Body,
    headers: Headers = Headers.empty,
  ): Request =
    Request(
      method = Method.POST,
      url = URL.fromPath(path),
      headers = headers,
      body = body,
      version = Version.`HTTP/1.1`,
    )

  private val builtEndpoint =
    Endpoint(RoutePattern(Method.POST, Path.root / "built"))
      .in(Schema[String])
      .out(Status.Created, MediaType("application", "vnd.built+json"), Schema[String])
      .outError(Status.NotFound, Schema[Int])

  private def jsonBody(value: String): Body =
    Body.fromArray(Schema[String].jsonCodec.encode(value), ContentType.`application/json`)

  def spec = suite("EndpointStatusMedia")(
    suite("response status codecs")(
      test("encodeResponse defaults to 200 Ok when no status codec is declared") {
        val codec    = HttpCodec.responseBody(Schema[String])
        val response = EndpointCodec.encodeResponse(codec, "hello")
        assertTrue(
          response.status == Status.Ok,
          response.headers.rawGet("Content-Type").toOption == Some("application/json"),
          EndpointCodec.decodeResponse(codec, response) == Right("hello"),
        )
      },
      test("encodeResponse renders declared Created (201), NotFound (404), Unauthorized (401), and custom statuses") {
        val createdCodec      = withStatus(HttpCodec.responseBody(Schema[String]), Status.Created)
        val notFoundCodec     = withStatus(HttpCodec.responseBody(Schema[String]), Status.NotFound)
        val unauthorizedCodec = withStatus(HttpCodec.responseBody(Schema[String]), Status.Unauthorized)
        val customStatus      = Status.fromInt(299)
        val customCodec       = withStatus(HttpCodec.responseBody(Schema[String]), customStatus)
        assertTrue(
          EndpointCodec.encodeResponse(createdCodec, "created").status == Status.Created,
          EndpointCodec.encodeResponse(notFoundCodec, "missing").status == Status.NotFound,
          EndpointCodec.encodeResponse(unauthorizedCodec, "denied").status == Status.Unauthorized,
          EndpointCodec.encodeResponse(customCodec, "custom").status == customStatus,
        )
      },
      test("encodeErrorResponse honors a declared error status and defaults undeclared errors to 400") {
        val notFoundCodec = withStatus(HttpCodec.responseBody(Schema[String]), Status.NotFound)
        val bareCodec     = HttpCodec.responseBody(Schema[String])
        assertTrue(
          EndpointCodec.encodeErrorResponse(notFoundCodec, "missing").status == Status.NotFound,
          EndpointCodec.encodeErrorResponse(bareCodec, "bad").status == Status.BadRequest,
        )
      },
      test("Fallback encodes each alternative with its own declared status and decodes by status") {
        val codec: HttpCodec[CodecKind.Response, Either[String, Int]] =
          HttpCodec.Fallback(
            withStatus(HttpCodec.responseBody(Schema[String]), Status.NotFound),
            withStatus(HttpCodec.responseBody(Schema[Int]), Status.Created),
            Alternator.fromEithers(eitherEithers[String, Int]),
          )
        val leftResponse  = EndpointCodec.encodeResponse(codec, Left("missing"))
        val rightResponse = EndpointCodec.encodeResponse(codec, Right(42))
        assertTrue(
          leftResponse.status == Status.NotFound,
          rightResponse.status == Status.Created,
          EndpointCodec.decodeResponse(codec, leftResponse) == Right(Left("missing")),
          EndpointCodec.decodeResponse(codec, rightResponse) == Right(Right(42)),
        )
      },
      test("conflicting status codecs in one Combine tree fail with a clear error") {
        val conflict =
          withStatus(
            withStatus(HttpCodec.responseBody(Schema[String]), Status.Ok),
            Status.Created,
          )
        val result   =
          try {
            EndpointCodec.encodeResponse(conflict, "x")
            None
          } catch {
            case e: IllegalArgumentException => Some(e.getMessage)
          }
        assertTrue(
          result.exists(_.contains("conflicting statuses")),
          EndpointCodec.responseStatuses(conflict).isLeft,
        )
      },
      test("route dispatch renders declared output/error statuses and client .call round-trips them") {
        val okRequest   = EndpointBridge.buildRequestPublic(statusEndpoint, (), 5)
        val errRequest  = EndpointBridge.buildRequestPublic(statusEndpoint, (), -1)
        val okResponse  = InProcessDispatcher.dispatch(statusRoute, okRequest)
        val errResponse = InProcessDispatcher.dispatch(statusRoute, errRequest)
        val client      = InProcessDispatcher.clientFor(statusRoute)
        val okResult    = statusEndpoint.call(client, 5)
        val errResult   = statusEndpoint.call(client, -1)
        assertTrue(
          okResponse.status == Status.Created,
          errResponse.status == Status.NotFound,
          okResult == 10,
          errResult == "negative",
        )
      },
      test("blocks Endpoint builder out/outError statuses and media types are honored by the bridge") {
        val outputValue: Either[String, Unit] = Left("hello")
        val errorValue: Either[Int, Unit]     = Left(404)
        val okResponse                        = EndpointCodec.encodeResponse(builtEndpoint.output, outputValue)
        val errResponse                       = EndpointCodec.encodeErrorResponse(builtEndpoint.error, errorValue)
        val request                           = EndpointBridge.buildRequestPublic(builtEndpoint, (), "hello")
        assertTrue(
          okResponse.status == Status.Created,
          okResponse.headers.rawGet("Content-Type").toOption == Some("application/vnd.built+json"),
          errResponse.status == Status.NotFound,
          request.headers.rawGet("Accept").toOption == Some("application/vnd.built+json"),
        )
      },
    ),
    suite("Accept negotiation")(
      test("exact Accept match selects the matching declared media type") {
        val request  =
          EndpointBridge.buildRequestPublic(mediaEndpoint, (), 7).setHeader("Accept", "application/problem+json")
        val response = InProcessDispatcher.dispatch(mediaRoute, request)
        val direct   = EndpointCodec.encodeResponse(mediaEndpoint.output, 7, request)
        assertTrue(
          response.status == Status.Created,
          response.headers.rawGet("Content-Type").toOption == Some("application/problem+json"),
          response.body.contentType.mediaType.fullType == "application/problem+json",
          direct.status == Status.Created,
          direct.headers.rawGet("Content-Type").toOption == Some("application/problem+json"),
        )
      },
      test("q-values pick the declared media type with the highest quality") {
        val request  = EndpointBridge
          .buildRequestPublic(mediaEndpoint, (), 7)
          .setHeader("Accept", "application/json;q=0.4, application/problem+json;q=0.9, text/plain;q=0.2")
        val response = InProcessDispatcher.dispatch(mediaRoute, request)
        assertTrue(response.headers.rawGet("Content-Type").toOption == Some("application/problem+json"))
      },
      test("type wildcard matches only that main type and wildcard any matches first declared") {
        val wildcardEndpoint: Endpoint[Unit, Int, String, Int, AuthType.None.type] = {
          val route      = RoutePattern(Method.POST, Path.root / "wild")
          val inputCodec = HttpCodec.requestBody(Schema[Int])
          val errorCodec = HttpCodec.responseBody(Schema[String])
          val outCodec   =
            withStatus(HttpCodec.responseBody(Schema[Int], Chunk(textMediaType, jsonMediaType)), Status.Ok)
          Endpoint(route, inputCodec, errorCodec, outCodec, AuthType.None, Doc.empty)
        }
        val route = wildcardEndpoint.implement[EndpointResultHandler.Id] { (n: Int) => n + 1 }
        val typed                                                                  = EndpointBridge
          .buildRequestPublic(wildcardEndpoint, (), 1)
          .setHeader("Accept", "application/*")
        val any                                                                    = EndpointBridge
          .buildRequestPublic(wildcardEndpoint, (), 1)
          .setHeader("Accept", "*/*")
        val typedResponse = InProcessDispatcher.dispatch(route, typed)
        val anyResponse   = InProcessDispatcher.dispatch(route, any)
        assertTrue(
          typedResponse.headers.rawGet("Content-Type").toOption == Some("application/json"),
          anyResponse.headers.rawGet("Content-Type").toOption == Some("text/plain"),
        )
      },
      test("application/*+json matches a structured-suffix media type") {
        val suffixEndpoint: Endpoint[Unit, Int, String, Int, AuthType.None.type] = {
          val route      = RoutePattern(Method.POST, Path.root / "suffix")
          val inputCodec = HttpCodec.requestBody(Schema[Int])
          val errorCodec = HttpCodec.responseBody(Schema[String])
          val outCodec   = withStatus(
            HttpCodec.responseBody(Schema[Int], Chunk(jsonMediaType, vendorMediaType)),
            Status.Ok,
          )
          Endpoint(route, inputCodec, errorCodec, outCodec, AuthType.None, Doc.empty)
        }
        val route = suffixEndpoint.implement[EndpointResultHandler.Id] { (n: Int) => n }
        val request                                                              = EndpointBridge
          .buildRequestPublic(suffixEndpoint, (), 1)
          .setHeader("Accept", "application/*+json")
        val response = InProcessDispatcher.dispatch(route, request)
        assertTrue(response.headers.rawGet("Content-Type").toOption == Some("application/vnd.api+json"))
      },
      test("unmatched or absent Accept falls back to the first declared media type") {
        val unmatched         = EndpointBridge
          .buildRequestPublic(mediaEndpoint, (), 7)
          .setHeader("Accept", "image/png")
        val absent            = EndpointBridge
          .buildRequestPublic(mediaEndpoint, (), 7)
          .removeHeader("Accept")
        val unmatchedResponse = InProcessDispatcher.dispatch(mediaRoute, unmatched)
        val absentResponse    = InProcessDispatcher.dispatch(mediaRoute, absent)
        assertTrue(
          unmatchedResponse.headers.rawGet("Content-Type").toOption == Some("application/json"),
          absentResponse.headers.rawGet("Content-Type").toOption == Some("application/json"),
        )
      },
      test("client buildRequest sets Content-Type from request media type and Accept from response media types") {
        val request = EndpointBridge.buildRequestPublic(mediaEndpoint, (), 7)
        assertTrue(
          request.headers.rawGet("Content-Type").toOption == Some("application/vnd.request+json"),
          request.headers.rawGet("Accept").toOption ==
            Some("application/json, application/problem+json, text/plain"),
          request.body.contentType.mediaType.fullType == "application/vnd.request+json",
        )
      },
    ),
    suite("request content-type gating")(
      test("JSON-ish application/json and +json content types decode through the schema JSON codec") {
        val jsonRequest   = requestWithBody(Path.root / "json", jsonBody("hello"))
        val vendorBody    = Body.fromArray(Schema[String].jsonCodec.encode("hello"), ContentType(vendorMediaType))
        val vendorRequest = requestWithBody(Path.root / "json", vendorBody)
        assertTrue(
          EndpointCodec.decodeRequest(jsonInputEndpoint.input, jsonRequest) == Right("hello"),
          EndpointCodec.decodeRequest(jsonInputEndpoint.input, vendorRequest) == Right("hello"),
        )
      },
      test("non-JSON request content type fails naming declared vs actual and never decodes as JSON") {
        val textBody = Body.fromArray(Schema[String].jsonCodec.encode("hello"), ContentType(textMediaType))
        val request  = requestWithBody(Path.root / "json", textBody)
        val result   = EndpointCodec.decodeRequest(jsonInputEndpoint.input, request)
        val detailed = EndpointCodec.decodeRequestWithStatus(jsonInputEndpoint.input, request)
        assertTrue(
          result.isLeft,
          result.left.getOrElse("").contains("application/json"),
          result.left.getOrElse("").contains("text/plain"),
          detailed.left.exists(_.status == Status.UnsupportedMediaType),
        )
      },
      test("declared non-JSON media type with matching non-JSON actual content type is unsupported") {
        val csvEndpoint: Endpoint[Unit, String, String, String, AuthType.None.type] = {
          val route      = RoutePattern(Method.POST, Path.root / "csv")
          val inputCodec = HttpCodec.requestBody(Schema[String], Chunk(MediaType("text", "csv")))
          val errorCodec = HttpCodec.responseBody(Schema[String])
          val outCodec   = HttpCodec.responseBody(Schema[String])
          Endpoint(route, inputCodec, errorCodec, outCodec, AuthType.None, Doc.empty)
        }
        val csvBody = Body.fromArray(Schema[String].jsonCodec.encode("hello"), ContentType(MediaType("text", "csv")))
        val request = requestWithBody(Path.root / "csv", csvBody)
        val result  = EndpointCodec.decodeRequest(csvEndpoint.input, request)
        assertTrue(
          result.isLeft,
          result.left.getOrElse("").contains("text/csv"),
          result.left.getOrElse("").contains("text/csv"),
        )
      },
      test("garbage bytes with a JSON content type fail as malformed JSON, not a silent value") {
        val garbageBody = Body.fromArray("not-json".getBytes("UTF-8"), ContentType.`application/json`)
        val request     = requestWithBody(Path.root / "json", garbageBody)
        val detailed    = EndpointCodec.decodeRequestWithStatus(jsonInputEndpoint.input, request)
        assertTrue(
          detailed.isLeft,
          detailed.left.exists(_.status == Status.BadRequest),
          detailed.left.exists(_.message.contains("JSON")),
        )
      },
      test("route dispatch returns 415 with a descriptive body for an unsupported request content type") {
        val textBody = Body.fromArray(Schema[String].jsonCodec.encode("hello"), ContentType(textMediaType))
        val request  = requestWithBody(Path.root / "json", textBody)
        val route    = jsonInputEndpoint.implement[EndpointResultHandler.Id] { (value: String) => value }
        val response = InProcessDispatcher.dispatch(route, request)
        assertTrue(
          response.status == Status.UnsupportedMediaType,
          response.body.asString().contains("text/plain"),
          response.body.asString().contains("application/json"),
        )
      },
      test("multipart content type without a boundary reports a 400 bad request") {
        val multipartType = ContentType(MediaType("multipart", "form-data"))
        val multipartBody = Body.fromArray("--boundary--".getBytes("UTF-8"), multipartType)
        val request       = requestWithBody(Path.root / "json", multipartBody)
        val detailed      = EndpointCodec.decodeRequestWithStatus(jsonInputEndpoint.input, request)
        assertTrue(
          detailed.isLeft,
          detailed.left.exists(_.status == Status.BadRequest),
          detailed.left.exists(_.message.contains("multipart")),
          detailed.left.exists(_.message.contains("Missing multipart boundary")),
        )
      },
    ),
    suite("client .call status and media-type round-trip")(
      test("captured request carries negotiated headers and non-200 output round-trips") {
        var captured: Request    = null
        val client               = new Client {
          def send(request: Request): Response = {
            captured = request
            InProcessDispatcher.dispatch(mediaRoute, request)
          }
        }
        val result: String | Int = mediaEndpoint.call(client, 7)
        assertTrue(
          result == 14,
          captured.headers.rawGet("Content-Type").toOption == Some("application/vnd.request+json"),
          captured.headers.rawGet("Accept").toOption ==
            Some("application/json, application/problem+json, text/plain"),
        )
      },
      test("declared error status round-trips the error body through .call") {
        val client               = InProcessDispatcher.clientFor(mediaRoute)
        val result: String | Int = mediaEndpoint.call(client, -1)
        assertTrue(result == "negative")
      },
      test("2xx non-200 and unknown 2xx statuses select output; unknown non-2xx selects error") {
        val outputBody = Schema[Int].jsonCodec.encode(99)
        val errorBody  = Schema[String].jsonCodec.encode("boom")
        val client2xx  = new Client {
          def send(request: Request): Response =
            Response(
              Status.fromInt(299),
              body = Body.fromArray(outputBody, ContentType.`application/json`),
            )
        }
        val client5xx  = new Client {
          def send(request: Request): Response =
            Response(
              Status.InternalServerError,
              body = Body.fromArray(errorBody, ContentType.`application/json`),
            )
        }
        val okResult   = statusEndpoint.call(client2xx, 1)
        val errResult  = statusEndpoint.call(client5xx, 1)
        assertTrue(okResult == 99, errResult == "boom")
      },
    ),
  )
}
