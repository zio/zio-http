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
package zio.http.h1

import java.nio.charset.StandardCharsets

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.endpoint.RoutePattern
import zio.blocks.maybe.Maybe
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h1.H1RawClientFixture._
import zio.http._

/**
 * Live HTTP/1.1 multipart upload coverage through a real loopback socket and
 * `LoomServer`: a multipart body reaches a handler, decodes with the v4
 * multipart engine, and the uploaded file bytes match exactly. Covers a
 * prefetched Content-Length upload, a chunked upload whose boundary is split
 * across wire chunks with a quoted boundary parameter, and a missing-boundary
 * rejection.
 */
object H1MultipartUploadSpec extends ZIOSpecDefault {

  private val BoundaryValue = "loom-h1-boundary"

  private def uploadRoute: Route[Any] =
    Route(
      RoutePattern(Method.POST, "/upload"),
      handler { (req: Request) =>
        req.asMultipartForm match {
          case Right(form) =>
            form.parts.collectFirst { case file: MultipartPart.Binary => file } match {
              case Some(file) =>
                responseAsResult(
                  Response(status = Status.Ok, body = Body.fromChunk(file.data))
                    .addHeader("x-field", form.getText("title").getOrElse(""))
                    .addHeader("x-filename", file.filename.getOrElse(""))
                    .addHeader("x-parts", form.parts.length.toString),
                )
              case None       =>
                responseAsResult(Response.text(Status.BadRequest, "no file part"))
            }
          case Left(error) =>
            responseAsResult(Response.text(Status.BadRequest, error.message))
        }
      },
    )

  private val routes: Routes[Any] = Routes(uploadRoute)

  private val payload: Chunk[Byte] =
    Chunk.fromArray(Array[Byte](0, 1, 2, 127, -1, 13, 10, 'h'.toByte, '1'.toByte, 0, 42))

  private val form: MultipartForm =
    MultipartForm(
      Chunk(
        MultipartPart.Text("title", "h1-upload"),
        MultipartPart.Binary(
          "file",
          payload,
          ContentType.`application/octet-stream`,
          Maybe.present("payload.bin"),
        ),
      ),
    )

  private def sendChunked(client: RawH1Client, bytes: Array[Byte], chunkSize: Int): Unit = {
    val size = math.max(1, chunkSize)
    var pos  = 0
    while (pos < bytes.length) {
      val end   = math.min(bytes.length, pos + size)
      val chunk = java.util.Arrays.copyOfRange(bytes, pos, end)
      client.sendRaw((Integer.toHexString(chunk.length) + "\r\n").getBytes(StandardCharsets.US_ASCII))
      client.sendRaw(chunk)
      client.sendRaw("\r\n".getBytes(StandardCharsets.US_ASCII))
      pos = end
    }
    client.sendRaw("0\r\n\r\n")
  }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1MultipartUploadSpec")(
      test("Content-Length multipart upload reaches the handler and file bytes match") {
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body        = Body.fromMultipartForm(form, Boundary(BoundaryValue))
              val bodyBytes   = body.toArray
              val contentType = body.contentType.render
              client.sendRaw(
                "POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: " + contentType +
                  "\r\nContent-Length: " + bodyBytes.length + "\r\n\r\n",
              )
              client.sendRaw(bodyBytes)
              val response    = client.readResponse()
              assertTrue(
                response.status == 200,
                response.header("x-field").contains("h1-upload"),
                response.header("x-filename").contains("payload.bin"),
                response.header("x-parts").contains("2"),
                response.body == payload,
              )
            } finally client.close()
          }
        }
      },
      test("chunked upload with a quoted boundary split across wire chunks decodes identically") {
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              val body      = MultipartForm.encode(form, Boundary(BoundaryValue))
              val bodyBytes = body.toArray
              client.sendRaw(
                "POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                  "Content-Type: multipart/form-data; boundary=\"" + BoundaryValue + "\"\r\n" +
                  "Transfer-Encoding: chunked\r\n\r\n",
              )
              sendChunked(client, bodyBytes, 7)
              val response  = client.readResponse()
              assertTrue(
                response.status == 200,
                response.header("x-field").contains("h1-upload"),
                response.header("x-filename").contains("payload.bin"),
                response.body == payload,
              )
            } finally client.close()
          }
        }
      },
      test("missing boundary on the request is rejected with MissingBoundary") {
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              client.sendRaw(
                "POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: multipart/form-data\r\n" +
                  "Content-Length: 3\r\n\r\nabc",
              )
              val response = client.readResponse()
              assertTrue(
                response.status == 400,
                response.bodyText == "Missing multipart boundary",
              )
            } finally client.close()
          }
        }
      },
    ) @@ sequential
}
