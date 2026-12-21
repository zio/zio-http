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
package zio.http

import java.io.{ByteArrayInputStream, InputStream}
import java.nio.charset.StandardCharsets
import java.util.zip.{GZIPInputStream, InflaterInputStream}

import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.maybe.Maybe
import zio.blocks.scope.Scope
import zio.blocks.schema.Schema
import zio.blocks.streams.Stream
import zio.http.ResultType._
import zio.test._

object CompressionSpec extends ZIOSpecDefault {

  private final case class ParentConfig(
    responseCompression: Option[ResponseCompressionConfig],
    requestDecompression: RequestDecompression,
  )
  private object ParentConfig {
    implicit val schema: Schema[ParentConfig] = Schema.derived[ParentConfig]
  }

  private val BigText: String       = "The quick brown fox jumps over the lazy dog. " * 200
  private val BigBytes: Array[Byte] = BigText.getBytes(StandardCharsets.UTF_8)

  private def run(
    request: Request,
    response: Response,
    config: ResponseCompressionConfig = ResponseCompressionConfig.default,
  ): Response = {
    val mw     = Compression.middleware(config)
    val routes = Routes(Route(RoutePattern.GET, Handler.succeed(response))) @@ mw
    routes.routes.toList.head.handler
      .handle(request, Context.empty.asInstanceOf[Context[Any]], (), Scope.global) match {
      case r: Response => r
      case Halt(r)     => r
    }
  }

  private def gzipRequest(header: String): Request =
    Request.get(URL.root).addHeader("accept-encoding", header)

  private def gunzip(chunk: Chunk[Byte]): Array[Byte] = {
    val in = new GZIPInputStream(new ByteArrayInputStream(chunk.toArray))
    try in.readAllBytes()
    finally in.close()
  }

  private def inflate(chunk: Chunk[Byte]): Array[Byte] = {
    val in = new InflaterInputStream(new ByteArrayInputStream(chunk.toArray))
    try in.readAllBytes()
    finally in.close()
  }

  private def textResponse(body: String = BigText, contentType: String = "text/plain"): Response =
    Response(Status.Ok, Headers("content-type" -> contentType), Body.fromString(body))

  private def throwsIae(body: => Any): Boolean =
    try {
      body
      false
    } catch {
      case _: IllegalArgumentException => true
    }

  def spec = suite("CompressionSpec")(
    suite("config")(
      test("has the documented defaults") {
        val config = ResponseCompressionConfig()
        assertTrue(config.level == 6) &&
        assertTrue(config.minBodyBytes == 1024L) &&
        assertTrue(config.mimeTypes.isEmpty)
      },
      test("validates level and minimum body bytes") {
        assertTrue(throwsIae(ResponseCompressionConfig(level = -1))) &&
        assertTrue(throwsIae(ResponseCompressionConfig(level = 10))) &&
        assertTrue(throwsIae(ResponseCompressionConfig(minBodyBytes = -1L)))
      },
      test("Schema round-trips") {
        val config = ResponseCompressionConfig(
          level = 9,
          minBodyBytes = 4096L,
          mimeTypes = Some(Set("text/*", "application/json")),
        )
        val back   = ResponseCompressionConfig.schema.fromDynamicValue(
          ResponseCompressionConfig.schema.toDynamicValue(config),
        )
        assertTrue(back == Right(config))
      },
      test("Schema.derived works for a parent config containing both types") {
        val cases = List(
          ParentConfig(Some(ResponseCompressionConfig()), RequestDecompression.Strict(2048L)),
          ParentConfig(None, RequestDecompression.Disabled),
          ParentConfig(Some(ResponseCompressionConfig(level = 1)), RequestDecompression.NonStrict(4096L)),
        )
        assertTrue(cases.forall { parent =>
          val back = ParentConfig.schema.fromDynamicValue(ParentConfig.schema.toDynamicValue(parent))
          back == Right(parent)
        })
      },
    ),
    suite("Accept-Encoding negotiation")(
      test("honors q-values: rejects gzip and selects deflate") {
        val out = run(gzipRequest("gzip;q=0, deflate;q=1"), textResponse())
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("deflate")) &&
        assertTrue(new String(inflate(out.body.toChunk), StandardCharsets.UTF_8) == BigText)
      },
      test("selects the higher q-value") {
        val out = run(gzipRequest("gzip;q=0.4, deflate;q=0.9"), textResponse())
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("deflate")) &&
        assertTrue(new String(inflate(out.body.toChunk), StandardCharsets.UTF_8) == BigText)
      },
      test("prefers gzip on a q-value tie") {
        val out = run(gzipRequest("gzip;q=0.8, deflate;q=0.8"), textResponse())
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(new String(gunzip(out.body.toChunk), StandardCharsets.UTF_8) == BigText)
      },
      test("skips when all supported codings have q=0") {
        val out = run(gzipRequest("gzip;q=0, deflate;q=0"), textResponse())
        assertTrue(!out.headers.has("content-encoding")) &&
        assertTrue(out.body.text == BigText)
      },
      test("matches gzip through a wildcard") {
        val out = run(gzipRequest("*;q=0.5"), textResponse())
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(new String(gunzip(out.body.toChunk), StandardCharsets.UTF_8) == BigText)
      },
      test("skips when the header is absent or offers only identity") {
        val absent = run(Request.get(URL.root), textResponse())
        val ident  = run(gzipRequest("identity"), textResponse())
        assertTrue(!absent.headers.has("content-encoding")) &&
        assertTrue(!ident.headers.has("content-encoding")) &&
        assertTrue(absent.body.text == BigText) &&
        assertTrue(ident.body.text == BigText)
      },
      test("honors typed Header.AcceptEncoding with q-values") {
        val header  = Header.AcceptEncoding.Multiple(
          Chunk(
            Header.AcceptEncoding.GZip(Maybe.present(0.2)),
            Header.AcceptEncoding.Deflate(Maybe.present(0.9)),
          ),
        )
        val request = Request.get(URL.root).addHeader(header)
        val out     = run(request, textResponse())
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("deflate")) &&
        assertTrue(new String(inflate(out.body.toChunk), StandardCharsets.UTF_8) == BigText)
      },
    ),
    suite("response compression")(
      test("gzip round-trips and updates framing headers") {
        val body     = Body.fromString(BigText)
        val response = Response(
          Status.Ok,
          Headers("content-type" -> "text/plain", "content-length" -> BigBytes.length.toString),
          body,
        )
        val out      = run(gzipRequest("gzip"), response)
        val vary     = out.headers.rawGetAll("vary").toList.mkString(",").toLowerCase
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(!out.headers.has("content-length")) &&
        assertTrue(vary.contains("accept-encoding")) &&
        assertTrue(out.body.length.toOption.isEmpty) &&
        assertTrue(BodyForwarding.rootOf(out.body) eq body) &&
        assertTrue(new String(gunzip(out.body.toChunk), StandardCharsets.UTF_8) == BigText)
      },
      test("deflate round-trips") {
        val out = run(gzipRequest("deflate"), textResponse())
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("deflate")) &&
        assertTrue(new String(inflate(out.body.toChunk), StandardCharsets.UTF_8) == BigText)
      },
      test("merges Accept-Encoding into an existing Vary header") {
        val response = Response(
          Status.Ok,
          Headers("content-type" -> "text/plain", "vary" -> "Origin"),
          Body.fromString(BigText),
        )
        val out      = run(gzipRequest("gzip"), response)
        val vary     = out.headers.rawGetAll("vary").toList.mkString(",")
        assertTrue(vary.toLowerCase.contains("origin")) &&
        assertTrue(vary.toLowerCase.contains("accept-encoding"))
      },
      test("does not eagerly consume a streaming body and compresses it incrementally") {
        val payload = new Array[Byte](200000)
        var i       = 0
        while (i < payload.length) {
          payload(i) = ((i * 31) ^ (i / 7)).toByte
          i += 1
        }
        var pulled  = 0L
        val source  = new InputStream {
          private val inner                                          = new ByteArrayInputStream(payload)
          override def read(): Int                                   = {
            val b = inner.read()
            if (b >= 0) pulled += 1
            b
          }
          override def read(b: Array[Byte], off: Int, len: Int): Int = {
            val n = inner.read(b, off, len)
            if (n > 0) pulled += n.toLong
            n
          }
        }
        val stream  = Stream.fromInputStream(source).catchAll(t => Stream.die(t))
        val body    = Body.fromStream(stream, ContentType.`text/plain`)
        val out     = run(gzipRequest("gzip"), Response(Status.Ok, Headers("content-type" -> "text/plain"), body))
        val before  = pulled
        val decoded = gunzip(out.body.toChunk)
        assertTrue(before == 0L) &&
        assertTrue(pulled == payload.length.toLong) &&
        assertTrue(Chunk.fromArray(decoded) == Chunk.fromArray(payload))
      },
      test("compresses a body with unknown length even when smaller than minBodyBytes") {
        val small = "tiny-body".getBytes(StandardCharsets.UTF_8)
        val body  = Body.fromStream(
          Stream.fromInputStream(new ByteArrayInputStream(small)).catchAll(t => Stream.die(t)),
          ContentType.`text/plain`,
        )
        val out   = run(
          gzipRequest("gzip"),
          Response(Status.Ok, Headers("content-type" -> "text/plain"), body),
          ResponseCompressionConfig(minBodyBytes = 1024L),
        )
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(new String(gunzip(out.body.toChunk), StandardCharsets.UTF_8) == "tiny-body")
      },
    ),
    suite("skips")(
      test("HEAD requests") {
        val out = run(
          Request.head(URL.root).addHeader("accept-encoding", "gzip"),
          textResponse(),
        )
        assertTrue(!out.headers.has("content-encoding")) &&
        assertTrue(out.body.text == BigText)
      },
      test("empty bodies") {
        val out = run(gzipRequest("gzip"), Response(Status.Ok, body = Body.empty))
        assertTrue(!out.headers.has("content-encoding")) &&
        assertTrue(out.body.isEmpty)
      },
      test("responses that already carry Content-Encoding") {
        val response =
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "content-encoding" -> "br"),
            Body.fromString(BigText),
          )
        val out      = run(gzipRequest("gzip"), response)
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("br")) &&
        assertTrue(out.body.text == BigText)
      },
      test("1xx, 204, and 304 statuses") {
        val statuses = List(Status(100), Status(103), Status.NoContent, Status.NotModified)
        assertTrue(statuses.forall { status =>
          val out = run(
            gzipRequest("gzip"),
            Response(status, Headers("content-type" -> "text/plain"), Body.fromString(BigText)),
          )
          !out.headers.has("content-encoding")
        })
      },
      test("text/event-stream") {
        val out = run(gzipRequest("gzip"), textResponse(BigText, "text/event-stream"))
        assertTrue(!out.headers.has("content-encoding")) &&
        assertTrue(out.body.text == BigText)
      },
      test("declared length smaller than minBodyBytes") {
        val out = run(gzipRequest("gzip"), textResponse("small body"))
        assertTrue(!out.headers.has("content-encoding")) &&
        assertTrue(out.body.text == "small body")
      },
      test("declared length equal to minBodyBytes is compressed") {
        val body = "0123456789"
        val out  = run(
          gzipRequest("gzip"),
          textResponse(body),
          ResponseCompressionConfig(minBodyBytes = 10L),
        )
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(new String(gunzip(out.body.toChunk), StandardCharsets.UTF_8) == body)
      },
      test("default excluded media types") {
        val excluded = List(
          "image/png",
          "audio/mpeg",
          "video/mp4",
          "font/woff2",
          "application/zip",
          "application/gzip",
          "application/pdf",
        )
        assertTrue(excluded.forall { mediaType =>
          val out = run(gzipRequest("gzip"), textResponse(BigText, mediaType))
          !out.headers.has("content-encoding")
        })
      },
      test("custom mimeTypes allowlist") {
        val config = ResponseCompressionConfig(minBodyBytes = 0L, mimeTypes = Some(Set("application/json", "text/*")))
        val json   =
          run(gzipRequest("gzip"), textResponse(BigText, "application/json"), config)
        val text   =
          run(gzipRequest("gzip"), textResponse(BigText, "text/plain; charset=UTF-8"), config)
        val image  =
          run(gzipRequest("gzip"), textResponse(BigText, "image/png"), config)
        assertTrue(json.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(text.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(!image.headers.has("content-encoding"))
      },
    ),
    suite("partial and transform controls")(
      test("206 responses are not compressed and get no Vary") {
        val partial = Response(Status(206), Headers("content-type" -> "text/plain"), Body.fromString(BigText))
        val out     = run(gzipRequest("gzip"), partial)
        assertTrue(
          !out.headers.has("content-encoding"),
          !out.headers.has("vary"),
          out.body.text == BigText,
        )
      },
      test("responses carrying Content-Range are not compressed") {
        val partial = Response(
          Status.Ok,
          Headers("content-type" -> "text/plain", "content-range" -> "bytes 0-99/2000"),
          Body.fromString(BigText),
        )
        val out     = run(gzipRequest("gzip"), partial)
        assertTrue(
          !out.headers.has("content-encoding"),
          !out.headers.has("vary"),
          out.body.text == BigText,
        )
      },
      test("Cache-Control: no-transform skips compression case-insensitively") {
        val responses = List(
          "no-transform",
          "public, No-Transform, max-age=60",
          "max-age=0,no-transform, must-revalidate",
        ).map(value =>
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "cache-control" -> value),
            Body.fromString(BigText),
          ),
        )
        assertTrue(responses.forall { response =>
          val out = run(gzipRequest("gzip"), response)
          !out.headers.has("content-encoding") &&
          !out.headers.has("vary") &&
          out.body.text == BigText
        })
      },
      test("Accept-Ranges alone does not exempt a full response") {
        val response = Response(
          Status.Ok,
          Headers("content-type" -> "text/plain", "accept-ranges" -> "bytes"),
          Body.fromString(BigText),
        )
        val out      = run(gzipRequest("gzip"), response)
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("gzip"))
      },
    ),
    suite("Vary and ETag transform semantics")(
      test("eligible responses get Vary: Accept-Encoding even for identity requests and absent Accept-Encoding") {
        val identityOut                                  = run(gzipRequest("identity"), textResponse())
        val absentOut                                    = run(Request.get(URL.root), textResponse())
        def varyValues(response: Response): List[String] =
          response.headers.rawGetAll("vary").toList.flatMap(_.split(",").toList.map(_.trim))
        assertTrue(
          !identityOut.headers.has("content-encoding"),
          !absentOut.headers.has("content-encoding"),
          identityOut.body.text == BigText,
          absentOut.body.text == BigText,
          varyValues(identityOut).exists(_.equalsIgnoreCase("Accept-Encoding")),
          varyValues(absentOut).exists(_.equalsIgnoreCase("Accept-Encoding")),
        )
      },
      test("Vary: Accept-Encoding is not duplicated and existing Vary values are preserved") {
        val existing                                     = Response(
          Status.Ok,
          Headers("content-type" -> "text/plain", "vary" -> "Origin, Accept-Encoding"),
          Body.fromString(BigText),
        )
        val added                                        = Response(
          Status.Ok,
          Headers("content-type" -> "text/plain", "vary" -> "Origin"),
          Body.fromString(BigText),
        )
        val existingOut                                  = run(gzipRequest("identity"), existing)
        val addedOut                                     = run(gzipRequest("identity"), added)
        def varyValues(response: Response): List[String] =
          response.headers.rawGetAll("vary").toList.flatMap(_.split(",").toList.map(_.trim.toLowerCase))
        assertTrue(
          varyValues(existingOut).count(_ == "accept-encoding") == 1,
          varyValues(existingOut).contains("origin"),
          varyValues(addedOut).count(_ == "accept-encoding") == 1,
          varyValues(addedOut).contains("origin"),
        )
      },
      test("strong ETag is weakened only when the body is transformed; weak ETags stay weak") {
        def withEtag(value: String): Response =
          Response(
            Status.Ok,
            Headers("content-type" -> "text/plain", "etag" -> value),
            Body.fromString(BigText),
          )
        val compressedStrong                  = run(gzipRequest("gzip"), withEtag("\"abc\""))
        val identityStrong                    = run(gzipRequest("identity"), withEtag("\"abc\""))
        val compressedWeak                    = run(gzipRequest("gzip"), withEtag("W/\"abc\""))
        def etag(response: Response)          = response.headers.rawGet("etag").toOption
        assertTrue(
          etag(compressedStrong).contains("W/\"abc\""),
          etag(identityStrong).contains("\"abc\""),
          etag(compressedWeak).contains("W/\"abc\""),
          compressedStrong.headers.rawGet("content-encoding").toOption.contains("gzip"),
        )
      },
    ),
  )
}
