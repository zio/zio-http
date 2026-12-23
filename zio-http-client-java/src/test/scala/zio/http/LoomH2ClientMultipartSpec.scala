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

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.maybe.Maybe
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

/**
 * End-to-end multipart round trip over the Loom HTTP/2 client leg: a
 * `MultipartForm` encoded on the client reaches a real `LoomServer` handler,
 * decodes with the v4 multipart engine, and the handler's echoed file bytes
 * match the original upload.
 */
object LoomH2ClientMultipartSpec extends ZIOSpecDefault {

  private val BoundaryValue = "client-h2-boundary"

  private val payload: Chunk[Byte] =
    Chunk.fromArray(Array[Byte](3, 1, 4, 1, 5, 9, 2, 6, 5, 3, 5, 13, 10, -1, 0, 7))

  private val routes: Routes[Any] =
    Routes(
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
                      .addHeader("x-filename", file.filename.getOrElse("")),
                  )
                case None       =>
                  responseAsResult(Response.text(Status.BadRequest, "no file part"))
              }
            case Left(error) =>
              responseAsResult(Response.text(Status.BadRequest, error.message))
          }
        },
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("LoomH2ClientMultipartSpec")(
      test("LoomH2ClientDriver uploads a multipart form and file bytes round-trip") {
        withServer { port =>
          ZIO.attemptBlocking {
            val form     = MultipartForm(
              Chunk(
                MultipartPart.Text("title", "client-h2"),
                MultipartPart.Binary(
                  "file",
                  payload,
                  ContentType.`application/octet-stream`,
                  Maybe.present("client-upload.bin"),
                ),
              ),
            )
            val body     = MultipartForm.encode(form, Boundary(BoundaryValue))
            val request  = Request
              .post(absUrl(s"http://127.0.0.1:$port/upload"), body)
              .addHeader("content-type", body.contentType.render)
            val response = LoomH2ClientDriver.default.send(request)
            assertTrue(
              response.status == Status.Ok,
              response.headers.rawGet("x-field") == Maybe.present("client-h2"),
              response.headers.rawGet("x-filename") == Maybe.present("client-upload.bin"),
              response.body.toArray.sameElements(payload.toArray[Byte]),
            )
          }
        }
      },
    ) @@ sequential

  private def absUrl(raw: String): URL =
    URL.parse(raw).fold(err => throw new IllegalArgumentException("Invalid test URL: " + err), identity)

  private def withServer[R](use: Int => ZIO[R, Throwable, TestResult]): ZIO[R & Scope, Throwable, TestResult] =
    ZIO
      .acquireRelease(
        ZIO.attempt(LoomServer(Connector(bind = BindAddress.localhost(0))).serve(routes, Context.empty)),
      )(handle => ZIO.succeed(handle.shutdownAndWait()))
      .flatMap { handle =>
        val port = handle.bindings.head.address match {
          case BoundAddress.Tcp(_, thePort) => thePort
          case other                        => throw new AssertionError("Expected TCP: " + other)
        }
        use(port)
      }
}
