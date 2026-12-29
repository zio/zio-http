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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.{DeflaterOutputStream, GZIPInputStream, GZIPOutputStream, InflaterInputStream}

import zio.blocks.chunk.Chunk
import zio.test._

object CompressionPolicySpec extends ZIOSpecDefault {

  private val BigText: String       = "The quick brown fox jumps over the lazy dog. " * 200
  private val BigBytes: Array[Byte] = BigText.getBytes(StandardCharsets.UTF_8)

  private def gzip(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val gz  = new GZIPOutputStream(out)
    gz.write(bytes)
    gz.finish()
    gz.close()
    out.toByteArray
  }

  private def deflate(bytes: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val d   = new DeflaterOutputStream(out)
    d.write(bytes)
    d.finish()
    d.close()
    out.toByteArray
  }

  private def gunzip(bytes: Array[Byte]): Array[Byte] = {
    val in = new GZIPInputStream(new ByteArrayInputStream(bytes))
    try in.readAllBytes()
    finally in.close()
  }

  private def inflate(bytes: Array[Byte]): Array[Byte] = {
    val in = new InflaterInputStream(new ByteArrayInputStream(bytes))
    try in.readAllBytes()
    finally in.close()
  }

  private def compact(bytes: Array[Byte]): Array[Byte] = {
    val in = new InflaterInputStream(new ByteArrayInputStream(bytes))
    try in.readAllBytes()
    finally in.close()
  }

  private def get(acceptEncoding: String): Request =
    Request.get(URL.root).addHeader("accept-encoding", acceptEncoding)

  private def response(body: Body = Body.fromString(BigText), contentType: String = "text/plain"): Response =
    Response(Status.Ok, Headers("content-type" -> contentType), body)

  private def compress(
    request: Request,
    resp: Response,
    config: ResponseCompressionConfig = ResponseCompressionConfig.default,
  ): Response =
    Compression.compressResponse(request, resp, config)

  private def bodyBytes(resp: Response): Array[Byte] = resp.body.toArray

  private def thrown(body: => Any): Option[Throwable] =
    try {
      body
      None
    } catch {
      case t: Throwable => Some(t)
    }

  private def requestBodyError(body: => Any): Option[RequestBodyException] =
    thrown(body).flatMap { error =>
      def find(t: Throwable, depth: Int): Option[RequestBodyException] =
        if (t == null || depth > 8) None
        else
          t match {
            case e: RequestBodyException => Some(e)
            case _                       => find(t.getCause, depth + 1)
          }
      find(error, 0)
    }

  def spec = suite("CompressionPolicySpec")(
    suite("response compression")(
      test("negotiates gzip/deflate by q-value and preserves headers") {
        val gzResp = compress(
          get("gzip"),
          response().copy(headers =
            Headers("content-type" -> "text/plain", "etag" -> "\"v1\"", "content-length" -> BigBytes.length.toString),
          ),
        )
        val dfReq  = get("deflate;q=0.9, gzip;q=0.5")
        val dfResp = compress(dfReq, response())
        assertTrue(
          gzResp.headers.rawGet("content-encoding").toOption == Some("gzip"),
          gzResp.headers.has("content-length") == false,
          gzResp.headers.rawGet("vary").toOption.exists(_.contains("Accept-Encoding")),
          gzResp.headers.rawGet("etag").toOption == Some("W/\"v1\""),
          gunzip(bodyBytes(gzResp)).sameElements(BigBytes),
          dfResp.headers.rawGet("content-encoding").toOption == Some("deflate"),
          inflate(bodyBytes(dfResp)).sameElements(BigBytes),
        )
      },
      test("strips stale representation digest headers when compressing") {
        val resp = response().copy(headers =
          Headers(
            "content-type"   -> "text/plain",
            "content-md5"    -> "stale-md5",
            "digest"         -> "sha-256=stale",
            "content-digest" -> "sha-256=:stale:",
            "repr-digest"    -> "sha-256=:stale:",
          ),
        )
        val out  = compress(get("gzip"), resp)
        assertTrue(
          out.headers.rawGet("content-encoding").toOption == Some("gzip"),
          !out.headers.has("content-md5"),
          !out.headers.has("digest"),
          !out.headers.has("content-digest"),
          !out.headers.has("repr-digest"),
        )
      },
      test("unavailable codings are not selected, eligible responses still vary") {
        val resp = compress(get("compress"), response())
        val id   = compress(Request.get(URL.root), response())
        assertTrue(
          resp.headers.has("content-encoding") == false,
          resp.headers.rawGet("vary").toOption.exists(_.contains("Accept-Encoding")),
          id.headers.has("content-encoding") == false,
          id.headers.rawGet("vary").toOption.exists(_.contains("Accept-Encoding")),
        )
      },
      test("skips HEAD, statuses, ranges, no-transform, existing encodings, thresholds, and media exclusions") {
        val getReq  = get("gzip")
        val cases   = List(
          compress(Request.head(URL.root).addHeader("accept-encoding", "gzip"), response()).headers
            .has("content-encoding"),
          compress(getReq, response().copy(status = Status.NoContent)).headers.has("content-encoding"),
          compress(getReq, response().copy(status = Status.NotModified)).headers.has("content-encoding"),
          compress(getReq, response().copy(status = Status.PartialContent)).headers.has("content-encoding"),
          compress(
            getReq,
            response().copy(headers = Headers("content-type" -> "text/plain", "content-range" -> "bytes 0-1/10")),
          ).headers.has("content-encoding"),
          compress(
            getReq,
            response().copy(headers =
              Headers("content-type" -> "text/plain", "cache-control" -> "public, no-transform"),
            ),
          ).headers.has("content-encoding"),
          compress(getReq, response(Body.fromString("tiny"))).headers.has("content-encoding"),
          compress(getReq, response(contentType = "image/png")).headers.has("content-encoding"),
          compress(getReq, response(contentType = "text/event-stream")).headers.has("content-encoding"),
        )
        val encoded = response().copy(headers = Headers("content-type" -> "text/plain", "content-encoding" -> "gzip"))
        assertTrue(cases.forall(_ == false), compress(getReq, encoded) eq encoded)
      },
    ),
    suite("request decompression")(
      test("decodes gzip, deflate, and stacked codings; strips encoding headers") {
        val gz                                   = gzip(BigBytes)
        val df                                   = deflate(BigBytes)
        val stacked                              = deflate(gzip(BigBytes))
        def req(enc: String, bytes: Array[Byte]) =
          Request
            .post(URL.root, Body.fromArray(bytes, ContentType.`application/json`))
            .addHeader("content-encoding", enc)
            .addHeader("content-length", bytes.length.toString)
        val cfg                                  = DecompressionConfig.serverDefault
        val r1 = Compression.decompressRequest(req("gzip", gz), cfg, 1L << 20).asInstanceOf[Request]
        val r2 = Compression.decompressRequest(req("deflate", df), cfg, 1L << 20).asInstanceOf[Request]
        val r3 = Compression.decompressRequest(req("gzip, deflate", stacked), cfg, 1L << 20).asInstanceOf[Request]
        assertTrue(
          r1.body.toArray.sameElements(BigBytes),
          r2.body.toArray.sameElements(BigBytes),
          r3.body.toArray.sameElements(BigBytes),
          !r1.headers.has("content-encoding"),
          !r1.headers.has("content-length"),
        )
      },
      test("rejects unknown in Reject mode and passes in PassThrough mode") {
        val req          = Request.post(URL.root, Body.fromString("x")).addHeader("content-encoding", "compress")
        val strict       = Compression.decompressRequest(req, DecompressionConfig.serverDefault, 1024L)
        val loose        = Compression.decompressRequest(
          req,
          DecompressionConfig.serverDefault.copy(unknownCoding = UnknownCodingPolicy.PassThrough),
          1024L,
        )
        val strictStatus = strict match {
          case response: Response => response.status
          case _                  => Status.Ok
        }
        assertTrue(
          strict.isInstanceOf[Response],
          strictStatus == Status.UnsupportedMediaType,
          loose eq req,
        )
      },
      test("malformed, trailing, and over-cap bodies fail on consumption") {
        val bytes     = BigBytes
        val gz        = gzip(bytes)
        val trailing  = gz ++ Array[Byte](1, 2, 3)
        val truncated = gz.dropRight(1)
        def decode(enc: String, raw: Array[Byte], cfg: DecompressionConfig, cap: Long): Request =
          Compression
            .decompressRequest(
              Request.post(URL.root, Body.fromArray(raw)).addHeader("content-encoding", enc),
              cfg,
              cap,
            )
            .asInstanceOf[Request]
        val malformed1                                                                          =
          requestBodyError(decode("gzip", trailing, DecompressionConfig.serverDefault, 1L << 20).body.toArray)
        val malformed2                                                                          =
          requestBodyError(decode("gzip", truncated, DecompressionConfig.serverDefault, 1L << 20).body.toArray)
        val tooLarge = requestBodyError(decode("gzip", gz, DecompressionConfig.serverDefault, 64L).body.toArray)
        assertTrue(
          malformed1.exists(_.isInstanceOf[RequestBodyException.Malformed]),
          malformed2.exists(_.isInstanceOf[RequestBodyException.Malformed]),
          tooLarge.exists(_.isInstanceOf[RequestBodyException.TooLarge]),
        )
      },
    ),
    suite("client policy")(
      test("does not decode 206 partial responses") {
        val gz       = gzip(BigBytes)
        val response =
          Response(Status.PartialContent, Headers("content-encoding" -> "gzip"), Body.fromArray(gz))
        val plan     = Compression.clientDecodePlan(response, DecompressionConfig.clientDefault, 1L << 20)
        assertTrue(plan == Left(response))
      },
      test("advertises available codings and plans decoding") {
        val cfg                   = DecompressionConfig.clientDefault
        val gz                    = gzip(BigBytes)
        val response              = Response(
          Status.Ok,
          Headers(
            "content-type"     -> "text/plain",
            "content-encoding" -> "gzip",
            "content-md5"      -> "stale-md5",
          ),
          Body.fromArray(gz),
        )
        val plan                  = Compression.clientDecodePlan(response, cfg, 1L << 20)
        val strict                = thrown(
          Compression.clientDecodePlan(
            Response(Status.Ok, Headers("content-encoding" -> "compress"), Body.fromString("x")),
            cfg.copy(unknownCoding = UnknownCodingPolicy.Reject),
            1024L,
          ),
        )
        val decoded               = plan match {
          case Right((codings, cap)) =>
            Compression.decodeClientBody(
              response,
              codings,
              cfg,
              cap,
              buffered = true,
              l => ResponseBodyTooLarge(l),
              d => new IOException(d),
            )
          case Left(_)               => response
        }
        val expectedAdvertisement =
          cfg.allowedCodings.filter(Compression.codingAvailable).map(_.token).mkString(", ")
        assertTrue(
          Compression.acceptEncodingValue(cfg) == Some(expectedAdvertisement),
          plan.isRight,
          strict.exists(_.isInstanceOf[IOException]),
          decoded.headers.has("content-encoding") == false,
          decoded.headers.has("content-md5") == false,
          bodyBytes(decoded).sameElements(BigBytes),
        )
      },
    ),
  )
}
