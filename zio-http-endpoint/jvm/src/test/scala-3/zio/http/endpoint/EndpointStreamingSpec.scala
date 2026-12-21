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

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import zio.http.testkit.InProcessDispatcher

import zio.test.*

import zio.blocks.chunk.Chunk
import zio.blocks.combinators.Tuples
import zio.blocks.context.Context
import zio.blocks.docs.Doc
import zio.blocks.endpoint.PathCodec._
import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, PathCodec, RoutePattern}
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.Schema
import zio.blocks.streams.Stream

import zio.http.{
  Body,
  ContentType,
  Headers,
  Method,
  MultipartForm,
  MultipartLimits,
  MultipartPart,
  Path,
  QueryParams,
  Request,
  Route,
  Status,
  URL,
  Version,
  asMultipartFormStream,
}

object EndpointStreamingSpec extends ZIOSpecDefault {

  private final case class Greeter(prefix: String)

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

  private val bodyEndpoint: Endpoint[Unit, String, Int, String, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "stream-body")
    val inputCodec  = HttpCodec.requestBody(Schema[String])
    val errorCodec  = HttpCodec.responseBody(Schema[Int])
    val outputCodec = HttpCodec.responseBody(Schema[String])
    Endpoint(route, inputCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val bodyRoute = bodyEndpoint.implement[EndpointResultHandler.Id] { (body: Body) =>
    body.asString()
  }

  private val streamRoute = bodyEndpoint.implement[EndpointResultHandler.Id] { (stream: Stream[Nothing, Byte]) =>
    stream.runCollect match {
      case Right(chunk) => new String(chunk.toArray, StandardCharsets.UTF_8)
      case Left(_)      => ""
    }
  }

  private val firstChunkRoute =
    bodyEndpoint.implement[EndpointResultHandler.Id] { (stream: Stream[Nothing, Byte]) =>
      stream.take(1L).runCollect match {
        case Right(chunk) if chunk.nonEmpty => chunk(0).toChar.toString
        case _                              => ""
      }
    }

  private val queryHeaderCodec: HttpCodec[CodecKind.Request, (String, String)] =
    HttpCodec.query[String]("tag", Schema[String]) ++
      HttpCodec.requestHeader[String]("X-Req", Schema[String])

  private val queryHeaderEndpoint: Endpoint[Unit, (String, String), Int, String, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "stream-meta")
    val errorCodec  = HttpCodec.responseBody(Schema[Int])
    val outputCodec = HttpCodec.responseBody(Schema[String])
    Endpoint(route, queryHeaderCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val queryHeaderRoute: Route[Greeter] =
    queryHeaderEndpoint.implement[EndpointResultHandler.Id] {
      (params: (String, String), body: Body, greeter: Greeter) =>
        s"${greeter.prefix}:${params._1}:${params._2}:${body.asString()}"
    }

  private val multipartStreamRoute =
    bodyEndpoint.implement[EndpointResultHandler.Id] { (body: Body) =>
      body.asMultipartFormStream(MultipartLimits(maxParts = 1)).runCollect match {
        case Right(parts) => parts.map(_.name).mkString(",")
        case Left(error)  => s"error:${error.message}"
      }
    }

  private val streamingMediaTypes =
    Chunk(MediaType("application", "octet-stream"), MediaType("text", "plain"))

  private val streamingOutEndpoint: Endpoint[Unit, String, Int, String, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "stream-out")
    val inputCodec  = HttpCodec.requestBody(Schema[String])
    val errorCodec  = HttpCodec.responseBody(Schema[Int])
    val outputCodec =
      withStatus(HttpCodec.responseBody(Schema[String], streamingMediaTypes), Status.Created)
    Endpoint(route, inputCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val pathStreamingEndpoint: Endpoint[Int, Unit, Int, String, AuthType.None.type] =
    Endpoint(
      Method.GET / "stream-pets" / PathCodec.int("petId"),
      HttpCodec.empty[CodecKind.Request],
      HttpCodec.responseBody(Schema[Int]),
      HttpCodec.responseBody(Schema[String]),
      AuthType.None,
      Doc.empty,
    )

  private def request(
    path: Path,
    input: String,
    headers: Headers = Headers.empty,
    body: Body = null,
  ): Request = {
    val requestBody =
      if (body eq null) Body.fromArray(Schema[String].jsonCodec.encode(input), ContentType.`application/json`)
      else body
    Request(
      method = Method.POST,
      url = URL.fromPath(path),
      headers = headers,
      body = requestBody,
      version = Version.`HTTP/1.1`,
    )
  }

  def spec = suite("EndpointStreaming")(
    suite("streaming request input")(
      test("handler parameter typed Body receives the raw request body instead of decoding the schema body") {
        val response = InProcessDispatcher.dispatch(
          bodyRoute,
          request(Path.root / "stream-body", "ignored", body = Body.fromString("raw-body")),
        )
        assertTrue(
          response.status == Status.Ok,
          EndpointCodec.decodeResponse(bodyEndpoint.output, response) == Right("raw-body"),
        )
      },
      test("handler parameter typed Stream[Nothing, Byte] consumes the raw body stream") {
        val response = InProcessDispatcher.dispatch(
          streamRoute,
          request(Path.root / "stream-body", "ignored", body = Body.fromString("raw-body")),
        )
        assertTrue(
          response.status == Status.Ok,
          EndpointCodec.decodeResponse(bodyEndpoint.output, response) == Right("raw-body"),
        )
      },
      test("streaming handler can consume only the first chunk without materializing the whole body") {
        var pulled      = 0
        val iterator    = new Iterator[Byte] {
          private val bytes    = "only-first-byte".getBytes(StandardCharsets.UTF_8)
          private var index    = 0
          def hasNext: Boolean = {
            if (index > 1) throw new AssertionError("stream was read past the first byte")
            index < bytes.length
          }
          def next(): Byte     = {
            if (index >= 1) throw new AssertionError("stream was materialized")
            val byte = bytes(index)
            index += 1
            pulled += 1
            byte
          }
        }
        val requestBody = Body.fromStream(Stream.fromIterator(iterator), ContentType.`text/plain`)
        val response    = InProcessDispatcher.dispatch(
          firstChunkRoute,
          request(Path.root / "stream-body", "ignored", body = requestBody),
        )
        assertTrue(
          response.status == Status.Ok,
          pulled == 1,
          EndpointCodec.decodeResponse(bodyEndpoint.output, response) == Right("o"),
        )
      },
      test("raw body injection coexists with decoded query/header Input and a Context parameter") {
        val url      = URL
          .fromPath(Path.root / "stream-meta")
          .addQueryParams(QueryParams("tag" -> "blue"))
        val req      = Request(
          method = Method.POST,
          url = url,
          headers = Headers("X-Req" -> "req-1"),
          body = Body.fromString("payload"),
          version = Version.`HTTP/1.1`,
        )
        val response = InProcessDispatcher.dispatchWith(queryHeaderRoute, req, Context(Greeter("hi")))
        assertTrue(
          response.status == Status.Ok,
          EndpointCodec.decodeResponse(queryHeaderEndpoint.output, response) == Right("hi:blue:req-1:payload"),
        )
      },
      test("decoded query/header Input validation still fails before the streaming handler runs") {
        val url      = URL
          .fromPath(Path.root / "stream-meta")
          .addQueryParams(QueryParams("tag" -> "blue"))
        val req      = Request(
          method = Method.POST,
          url = url,
          headers = Headers.empty,
          body = Body.fromString("payload"),
          version = Version.`HTTP/1.1`,
        )
        val response = InProcessDispatcher.dispatchWith(queryHeaderRoute, req, Context(Greeter("hi")))
        assertTrue(response.status == Status.BadRequest)
      },
      test("streaming multipart body preserves MultipartLimits and yields typed errors") {
        val form     = MultipartForm(
          Chunk(
            MultipartPart.Simple("a", "1"),
            MultipartPart.Simple("b", "2"),
          ),
        )
        val req      = request(Path.root / "stream-body", "ignored", body = MultipartForm.encode(form))
        val response = InProcessDispatcher.dispatch(multipartStreamRoute, req)
        val body     = EndpointCodec.decodeResponse(bodyEndpoint.output, response)
        assertTrue(
          response.status == Status.Ok,
          body.exists(_.startsWith("error:Multipart limit 'parts' exceeded")),
          body.exists(_.contains("2 > 1")),
        )
      },
    ),
    suite("streaming response output")(
      test("implementStreaming returns the Body stream without materializing and sets status/media type") {
        val pulls            = new AtomicInteger(0)
        val bytes            = "streamed-response".getBytes(StandardCharsets.UTF_8)
        val iterator         = new Iterator[Byte] {
          private var index    = 0
          def hasNext: Boolean = index < bytes.length
          def next(): Byte     = {
            pulls.incrementAndGet()
            val byte = bytes(index)
            index += 1
            byte
          }
        }
        val route            = streamingOutEndpoint.implementStreaming[EndpointResultHandler.Id] { (input: String) =>
          if (input == "fail") 42
          else Body.fromStream(Stream.fromIterator(iterator), ContentType.`application/octet-stream`)
        }
        val response         = InProcessDispatcher.dispatch(route, request(Path.root / "stream-out", "go"))
        val pullsBeforeDrain = pulls.get()
        val drained          = response.body.toStream.runCollect
        assertTrue(
          response.status == Status.Created,
          response.headers.rawGet("Content-Type").toOption == Some("application/octet-stream"),
          pullsBeforeDrain == 0,
          drained.isRight,
          drained.toOption.exists(_.toArray.toSeq == bytes.toSeq),
          pulls.get() > 0,
        )
      },
      test("streaming response media type honors the request Accept header") {
        val bytes    = "negotiated".getBytes(StandardCharsets.UTF_8)
        val route    = streamingOutEndpoint.implementStreaming[EndpointResultHandler.Id] { (input: String) =>
          if (input == "fail") 42
          else Body.fromChunk(Chunk.fromArray(bytes), ContentType.`application/octet-stream`)
        }
        val req      = request(
          Path.root / "stream-out",
          "go",
          headers = Headers("Accept" -> "text/plain"),
        )
        val response = InProcessDispatcher.dispatch(route, req)
        assertTrue(
          response.status == Status.Created,
          response.headers.rawGet("Content-Type").toOption == Some("text/plain"),
          response.body.toArray.toSeq == bytes.toSeq,
        )
      },
      test("streaming response error union encodes through the endpoint error codec") {
        val route    = streamingOutEndpoint.implementStreaming[EndpointResultHandler.Id] { (input: String) =>
          if (input == "fail") 42
          else Body.fromChunk(Chunk.fromArray("ok".getBytes(StandardCharsets.UTF_8)))
        }
        val response = InProcessDispatcher.dispatch(route, request(Path.root / "stream-out", "fail"))
        assertTrue(
          response.status == Status.BadRequest,
          EndpointCodec.decodeResponse(streamingOutEndpoint.error, response) == Right(42),
        )
      },
      test("implementStreaming receives PathInput route variables") {
        val route    = pathStreamingEndpoint.implementStreaming[EndpointResultHandler.Id] { (petId: Int) =>
          Body.fromString(s"pet-$petId")
        }
        val req      = EndpointBridge.buildRequestPublic(pathStreamingEndpoint, 7, ())
        val response = InProcessDispatcher.dispatch(route, req)
        assertTrue(
          response.status == Status.Ok,
          response.body.asString() == "pet-7",
        )
      },
    ),
  )
}
