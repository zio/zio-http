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
package zio.http.h2

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.endpoint.RoutePattern
import zio.blocks.maybe.Maybe
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h2.H2RawClientFixture._
import zio.http._

/**
 * Live HTTP/2 multipart upload coverage over the raw client fixture: the
 * multipart body is split across multiple DATA frames (including inside
 * boundary lines), reaches a real handler, and the decoded file bytes match
 * exactly. Also pins the missing-boundary rejection over H2.
 */
object H2MultipartUploadSpec extends ZIOSpecDefault {

  private val BoundaryValue = "loom-h2-boundary"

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
    Chunk.fromArray(Array[Byte](9, 8, 7, 0, 13, 10, -128, 127, 1, 2, 3, 4, 5, 6))

  private val form: MultipartForm =
    MultipartForm(
      Chunk(
        MultipartPart.Text("title", "h2-upload"),
        MultipartPart.Binary(
          "file",
          payload,
          ContentType.`application/octet-stream`,
          Maybe.present("h2-payload.bin"),
        ),
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2MultipartUploadSpec")(
      test("multipart upload split across DATA frames reaches the handler and file bytes match") {
        withRawServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH2Client(port)
            try {
              val body      = MultipartForm.encode(form, Boundary(BoundaryValue))
              val bodyBytes = body.toArray
              val response  = client.roundTripWithHeaders(
                "POST",
                "/upload",
                List("content-type" -> ("multipart/form-data; boundary=" + BoundaryValue)),
                Chunk.fromArray(bodyBytes),
                streamId = 1,
                dataChunkSize = 11,
              )
              assertTrue(
                response.status == 200,
                response.header("x-field").contains("h2-upload"),
                response.header("x-filename").contains("h2-payload.bin"),
                response.header("x-parts").contains("2"),
                response.body == payload,
              )
            } finally client.close()
          }
        }
      },
      test("missing boundary on the request is rejected with MissingBoundary") {
        withRawServer(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH2Client(port)
            try {
              val response = client.roundTripWithHeaders(
                "POST",
                "/upload",
                List("content-type" -> "multipart/form-data"),
                Chunk.fromArray("abc".getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                streamId = 1,
              )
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
