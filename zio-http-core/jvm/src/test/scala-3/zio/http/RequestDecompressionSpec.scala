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

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.{DeflaterOutputStream, GZIPOutputStream}

import zio.blocks.chunk.Chunk
import zio.test._

object RequestDecompressionSpec extends ZIOSpecDefault {

  private val Payload: String           = """{"message":"hello compressed world","items":[1,2,3,4,5]}"""
  private val PayloadBytes: Array[Byte] = Payload.getBytes(StandardCharsets.UTF_8)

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
    val dos = new DeflaterOutputStream(out)
    dos.write(bytes)
    dos.finish()
    dos.close()
    out.toByteArray
  }

  private def requestWith(encoding: String, compressed: Array[Byte]): Request =
    Request
      .post(URL.root, Body.fromChunk(Chunk.fromArray(compressed), ContentType.`application/json`))
      .addHeader("content-type", "application/json")
      .addHeader("content-encoding", encoding)
      .addHeader("content-length", compressed.length.toString)

  private def expectRequest(result: Request | Response): Request =
    result match {
      case request: Request   => request
      case response: Response =>
        throw new AssertionError(s"Expected Request but got Response(${response.status})")
    }

  private def expectResponse(result: Request | Response): Response =
    result match {
      case response: Response => response
      case request: Request   => throw new AssertionError(s"Expected Response but got Request(${request.method})")
    }

  private def thrown(body: => Any): Option[Throwable] =
    try {
      body
      None
    } catch {
      case error: Throwable => Some(error)
    }

  private def deflated(body: => Any): Option[Throwable] =
    thrown(body).flatMap { error =>
      error match {
        case requestBody: RequestBodyException => Some(requestBody)
        case other                             =>
          Option(other.getCause).collect { case requestBody: RequestBodyException => requestBody }
      }
    }

  private def throwsIae(body: => Any): Boolean =
    try {
      body
      false
    } catch {
      case _: IllegalArgumentException => true
    }

  def spec = suite("RequestDecompressionSpec")(
    suite("config and schema")(
      test("defaults and validation") {
        assertTrue(RequestDecompression.Strict().maxDecompressedSize == 32L * 1024L * 1024L) &&
        assertTrue(RequestDecompression.NonStrict().maxDecompressedSize == 32L * 1024L * 1024L) &&
        assertTrue(throwsIae(RequestDecompression.Strict(-1L))) &&
        assertTrue(throwsIae(RequestDecompression.NonStrict(-1L)))
      },
      test("Schema round-trips every policy") {
        val policies = List(
          RequestDecompression.Disabled,
          RequestDecompression.Strict(1024L),
          RequestDecompression.NonStrict(2048L),
        )
        assertTrue(policies.forall { policy =>
          RequestDecompression.schema.fromDynamicValue(RequestDecompression.schema.toDynamicValue(policy)) == Right(
            policy,
          )
        })
      },
    ),
    suite("decoding")(
      test("gzip and deflate round-trip in Strict and NonStrict modes") {
        val modes = List(RequestDecompression.Strict(), RequestDecompression.NonStrict())
        val held  = List("gzip" -> gzip(PayloadBytes), "deflate" -> deflate(PayloadBytes))
        assertTrue(modes.forall { mode =>
          held.forall { case (encoding, compressed) =>
            val out = expectRequest(Compression.decompressRequest(requestWith(encoding, compressed), mode))
            !out.headers.has("content-encoding") &&
            !out.headers.has("content-length") &&
            out.headers.rawGet("content-type").toOption.contains("application/json") &&
            out.body.contentType == ContentType.`application/json` &&
            out.body.length.toOption.isEmpty &&
            out.body.text == Payload
          }
        })
      },
      test("decompresses a multi-chunk streaming body") {
        val bytes   = new Array[Byte](150000)
        var i       = 0
        while (i < bytes.length) {
          bytes(i) = ((i * 131) ^ (i / 11)).toByte
          i += 1
        }
        val out     = expectRequest(
          Compression.decompressRequest(requestWith("gzip", gzip(bytes)), RequestDecompression.Strict()),
        )
        val decoded = out.body.toChunk.toArray
        assertTrue(Chunk.fromArray(decoded) == Chunk.fromArray(bytes))
      },
      test("Disabled leaves a compressed request untouched") {
        val compressed = gzip(PayloadBytes)
        val request    = requestWith("gzip", compressed)
        val out        = expectRequest(Compression.decompressRequest(request, RequestDecompression.Disabled))
        assertTrue(out eq request) &&
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("gzip")) &&
        assertTrue(Chunk.fromArray(out.body.toChunk.toArray) == Chunk.fromArray(compressed))
      },
      test("absent and identity Content-Encoding are untouched") {
        val plain = Request.post(URL.root, Body.fromString(Payload))
        val ident = plain.addHeader("content-encoding", "identity")
        val noOut = expectRequest(Compression.decompressRequest(plain, RequestDecompression.Strict()))
        val idOut = expectRequest(Compression.decompressRequest(ident, RequestDecompression.Strict()))
        assertTrue(noOut eq plain) &&
        assertTrue(idOut eq ident) &&
        assertTrue(idOut.body.text == Payload)
      },
    ),
    suite("unknown Content-Encoding")(
      test("Strict rejects with 415") {
        val compressed = gzip(PayloadBytes)
        val request    = requestWith("br", compressed)
        val response   = expectResponse(Compression.decompressRequest(request, RequestDecompression.Strict()))
        assertTrue(response.status == Status.UnsupportedMediaType)
      },
      test("NonStrict passes the request through unchanged") {
        val compressed = gzip(PayloadBytes)
        val request    = requestWith("br", compressed)
        val out        = expectRequest(Compression.decompressRequest(request, RequestDecompression.NonStrict()))
        assertTrue(out eq request) &&
        assertTrue(out.headers.rawGet("content-encoding").toOption.contains("br")) &&
        assertTrue(Chunk.fromArray(out.body.toChunk.toArray) == Chunk.fromArray(compressed))
      },
    ),
    suite("bounds and failures")(
      test("output cap raises RequestBodyException.TooLarge in Strict mode") {
        val compressed = gzip(Array.fill[Byte](10000)('a'.toByte))
        val out        = expectRequest(
          Compression.decompressRequest(
            requestWith("gzip", compressed),
            RequestDecompression.Strict(maxDecompressedSize = 1024L),
          ),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(failure.exists(_.isInstanceOf[RequestBodyException.TooLarge])) &&
        assertTrue(failure.collect { case tooLarge: RequestBodyException.TooLarge => tooLarge.limit }.contains(1024L))
      },
      test("output cap raises RequestBodyException.TooLarge in NonStrict mode") {
        val compressed = deflate(Array.fill[Byte](10000)('b'.toByte))
        val out        = expectRequest(
          Compression.decompressRequest(
            requestWith("deflate", compressed),
            RequestDecompression.NonStrict(maxDecompressedSize = 512L),
          ),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(failure.exists(_.isInstanceOf[RequestBodyException.TooLarge])) &&
        assertTrue(failure.collect { case tooLarge: RequestBodyException.TooLarge => tooLarge.limit }.contains(512L))
      },
      test("truncated gzip input is Malformed") {
        val compressed = gzip(PayloadBytes)
        val truncated  = compressed.dropRight(5)
        val out        = expectRequest(
          Compression.decompressRequest(requestWith("gzip", truncated), RequestDecompression.Strict()),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(failure.exists(_.isInstanceOf[RequestBodyException.Malformed]))
      },
      test("truncated deflate input is Malformed") {
        val compressed = deflate(PayloadBytes)
        val truncated  = compressed.take(compressed.length / 2)
        val out        = expectRequest(
          Compression.decompressRequest(requestWith("deflate", truncated), RequestDecompression.Strict()),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(failure.exists(_.isInstanceOf[RequestBodyException.Malformed]))
      },
      test("corrupt gzip payload is Malformed") {
        val compressed = gzip(PayloadBytes)
        val corrupt    = compressed.clone()
        corrupt(12) = (corrupt(12) ^ 0xff).toByte
        val out        = expectRequest(
          Compression.decompressRequest(requestWith("gzip", corrupt), RequestDecompression.Strict()),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(failure.exists(_.isInstanceOf[RequestBodyException.Malformed]))
      },
      test("gzip with a bad CRC is Malformed") {
        val compressed = gzip(PayloadBytes)
        val corrupt    = compressed.clone()
        corrupt(corrupt.length - 6) = (corrupt(corrupt.length - 6) ^ 0xff).toByte
        val out        = expectRequest(
          Compression.decompressRequest(requestWith("gzip", corrupt), RequestDecompression.Strict()),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(failure.exists(_.isInstanceOf[RequestBodyException.Malformed]))
      },
      test("corrupt deflate payload is Malformed") {
        val compressed = deflate(PayloadBytes)
        val corrupt    = compressed.clone()
        corrupt(2) = (corrupt(2) ^ 0x7f).toByte
        val out        = expectRequest(
          Compression.decompressRequest(requestWith("deflate", corrupt), RequestDecompression.Strict()),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(failure.exists(_.isInstanceOf[RequestBodyException.Malformed]))
      },
      test("caller maxDecompressedBytes narrows the effective output cap") {
        val compressed                          = gzip(Array.fill[Byte](10000)('c'.toByte))
        val narrowed                            = expectRequest(
          Compression.decompressRequest(
            requestWith("gzip", compressed),
            RequestDecompression.Strict(maxDecompressedSize = 100000L),
            512L,
          ),
        )
        val policyWins                          = expectRequest(
          Compression.decompressRequest(
            requestWith("gzip", compressed),
            RequestDecompression.Strict(maxDecompressedSize = 256L),
            512L,
          ),
        )
        def limitOf(out: Request): Option[Long] =
          deflated(out.body.toChunk).collect { case tooLarge: RequestBodyException.TooLarge => tooLarge.limit }
        assertTrue(
          limitOf(narrowed).contains(512L),
          limitOf(policyWins).contains(256L),
        )
      },
      test("negative caller cap is rejected") {
        val compressed = gzip(PayloadBytes)
        assertTrue(
          throwsIae(
            Compression.decompressRequest(
              requestWith("gzip", compressed),
              RequestDecompression.Strict(),
              -1L,
            ),
          ),
        )
      },
      test("two-argument decompressRequest keeps the policy cap") {
        val compressed = gzip(Array.fill[Byte](2048)('d'.toByte))
        val out        = expectRequest(
          Compression.decompressRequest(
            requestWith("gzip", compressed),
            RequestDecompression.Strict(maxDecompressedSize = 128L),
          ),
        )
        val failure    = deflated(out.body.toChunk)
        assertTrue(
          failure.collect { case tooLarge: RequestBodyException.TooLarge => tooLarge.limit }.contains(128L),
        )
      },
    ),
  )
}
