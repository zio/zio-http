/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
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

import scala.annotation.nowarn

import zio._
import zio.test._

import zio.stream.ZStream

import zio.schema.{DeriveSchema, Schema}

import zio.http.Method._
import zio.http._
import zio.http.codec._
import zio.http.endpoint.EndpointSpec.ImageMetadata
import zio.http.forms.Fixtures.formField

@nowarn("msg=possible missing interpolator")
@nowarn("msg=dead code")
object MultipartSpec extends ZIOHttpSpec {
  def spec = suite("MultipartSpec")(
    suite("multipart/form-data")(
      test("multiple outputs produce multipart response") {
        check(
          Gen.alphaNumericString,
          Gen.int(1, Int.MaxValue),
          Gen.int(1, Int.MaxValue),
          Gen.alphaNumericString,
          Gen.instant,
        ) { (title, width, height, description, createdAt) =>
          for {
            bytes <- Random.nextBytes(1024)
            route =
              Endpoint(GET / "test-form")
                .outCodec(
                  HttpCodec.binaryStream("image", MediaType.image.png) ++
                    HttpCodec.content[String]("title", MediaType.text.`plain`) ++
                    HttpCodec.content[Int]("width", MediaType.text.`plain`) ++
                    HttpCodec.content[Int]("height", MediaType.text.`plain`) ++
                    HttpCodec.content[ImageMetadata]("metadata"),
                )
                .implementHandler {
                  Handler.succeed(
                    (
                      ZStream.fromChunk(bytes),
                      title,
                      width,
                      height,
                      ImageMetadata(description, createdAt),
                    ),
                  )
                }
            result   <- route.toRoutes.runZIO(Request.get(URL.decode("/test-form").toOption.get)).exit
            response <- result match {
              case Exit.Success(value) => ZIO.succeed(value)
              case Exit.Failure(cause) =>
                cause.failureOrCause match {
                  case Left(response) => ZIO.succeed(response)
                  case Right(cause)   => ZIO.failCause(cause)
                }
            }
            form     <- response.body.asMultipartForm.orDie
            mediaType = response.header(Header.ContentType).map(_.mediaType)
          } yield assertTrue(
            mediaType == Some(MediaType.multipart.`form-data`),
            form.formData.size == 5,
            form.formData.map(_.name).toSet == Set("image", "title", "width", "height", "metadata"),
            form.get("image").map(_.contentType) == Some(MediaType.image.png),
            form.get("image").map(_.asInstanceOf[FormField.Binary].data) == Some(bytes),
            form.get("title").map(_.asInstanceOf[FormField.Text].value) == Some(title),
            form.get("width").map(_.asInstanceOf[FormField.Text].value) == Some(width.toString),
            form.get("height").map(_.asInstanceOf[FormField.Text].value) == Some(height.toString),
            form.get("metadata").map(_.asInstanceOf[FormField.Text].value) == Some(
              s"""{"description":"$description","createdAt":"$createdAt"}""",
            ),
          )
        }
      },
      test("outputs without name get automatically generated names") {
        check(
          Gen.alphaNumericString,
          Gen.int(1, Int.MaxValue),
          Gen.int(1, Int.MaxValue),
          Gen.alphaNumericString,
          Gen.instant,
        ) { (title, width, height, description, createdAt) =>
          for {
            bytes <- Random.nextBytes(1024)
            route =
              Endpoint(GET / "test-form")
                .outCodec(
                  HttpCodec.binaryStream(MediaType.image.png) ++
                    HttpCodec.content[String](MediaType.text.`plain`) ++
                    HttpCodec.content[Int](MediaType.text.`plain`) ++
                    HttpCodec.content[Int](MediaType.text.`plain`) ++
                    HttpCodec.content[ImageMetadata],
                )
                .implementHandler {
                  Handler.succeed(
                    (
                      ZStream.fromChunk(bytes),
                      title,
                      width,
                      height,
                      ImageMetadata(description, createdAt),
                    ),
                  )
                }
            result   <- route.toRoutes.runZIO(Request.get(URL.decode("/test-form").toOption.get)).exit
            response <- result match {
              case Exit.Success(value) => ZIO.succeed(value)
              case Exit.Failure(cause) =>
                cause.failureOrCause match {
                  case Left(response) => ZIO.succeed(response)
                  case Right(cause)   => ZIO.failCause(cause)
                }
            }
            form     <- response.body.asMultipartForm.orDie
            mediaType = response.header(Header.ContentType).map(_.mediaType)
          } yield assertTrue(
            mediaType == Some(MediaType.multipart.`form-data`),
            form.formData.size == 5,
            form.formData.map(_.name).toSet == Set("field0", "field1", "field2", "field3", "field4"),
            form.get("field0").map(_.contentType) == Some(MediaType.image.png),
            form.get("field0").map(_.asInstanceOf[FormField.Binary].data) == Some(bytes),
            form.get("field1").map(_.asInstanceOf[FormField.Text].value) == Some(title),
            form.get("field2").map(_.asInstanceOf[FormField.Text].value) == Some(width.toString),
            form.get("field3").map(_.asInstanceOf[FormField.Text].value) == Some(height.toString),
            form.get("field4").map(_.asInstanceOf[FormField.Text].value) == Some(
              s"""{"description":"$description","createdAt":"$createdAt"}""",
            ),
          )
        }
      },
      test("multiple inputs got decoded from multipart/form-data body") {
        check(Gen.alphaNumericString, Gen.alphaNumericString, Gen.instant) { (title, description, createdAt) =>
          for {
            bytes <- Random.nextBytes(1024)
            route =
              Endpoint(POST / "test-form")
                .inStream[Byte]("uploaded-image", Doc.p("Image data"))
                .in[String]("title")
                .in[ImageMetadata]("metadata", Doc.p("Image metadata with description and creation date and time"))
                .out[(Long, String, ImageMetadata)]
                .implementHandler {
                  Handler.fromFunctionZIO { case (stream, title, metadata) =>
                    stream.runCount.map(count => (count, title, metadata))
                  }
                }
            form  = Form(
              FormField.simpleField("title", title),
              FormField.textField(
                "metadata",
                s"""{"description":"$description","createdAt":"$createdAt"}""",
                MediaType.application.json,
              ),
              FormField.binaryField("uploaded-image", bytes, MediaType.image.png),
            )
            boundary <- Boundary.randomUUID
            result   <- route.toRoutes
              .runZIO(
                Request.post(URL.decode("/test-form").toOption.get, Body.fromMultipartForm(form, boundary)),
              )
              .exit
            response <- result match {
              case Exit.Success(value) => ZIO.succeed(value)
              case Exit.Failure(cause) =>
                cause.failureOrCause match {
                  case Left(response) => ZIO.succeed(response)
                  case Right(cause)   => ZIO.failCause(cause)
                }
            }
            result   <- response.body.asString.orDie
          } yield assertTrue(
            result == s"""[[1024,"$title"],{"description":"$description","createdAt":"$createdAt"}]""",
          )
        }
      },
      test("single input gets decoded from a multipart/form-data body") {
        val endpoint =
          Endpoint(POST / "test-form")
            .in[Chunk[Byte]]("file")
            .out[Chunk[Byte]]
            .implementPurely(bytes => bytes)

        for {
          bytes    <- Random.nextBytes(1024)
          boundary <- Boundary.randomUUID
          form = Form(FormField.binaryField("file", bytes, MediaType.application.`octet-stream`))
          result   <- endpoint.toRoutes
            .runZIO(Request.post(URL.decode("/test-form").toOption.get, Body.fromMultipartForm(form, boundary)))
            .exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
          body     <- response.body.asChunk.orDie
        } yield assertTrue(
          response.status == Status.Ok,
          body == bytes,
        )
      },
      test("single input gets decoded when only the header carries the multipart boundary") {
        val endpoint =
          Endpoint(POST / "test-form")
            .in[Chunk[Byte]]("file")
            .out[Chunk[Byte]]
            .implementPurely(bytes => bytes)

        for {
          bytes    <- Random.nextBytes(1024)
          boundary <- Boundary.randomUUID
          form = Form(FormField.binaryField("file", bytes, MediaType.application.`octet-stream`))
          multipartBytes <- form.multipartBytes(boundary).runCollect
          request = Request
            .post(URL.decode("/test-form").toOption.get, Body.fromChunk(multipartBytes))
            .addHeader(Header.ContentType(MediaType.multipart.`form-data`, Some(boundary)))
          result   <- endpoint.toRoutes.runZIO(request).exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
          body     <- response.body.asChunk.orDie
        } yield assertTrue(
          response.status == Status.Ok,
          body == bytes,
        )
      },
      test("single input rejects a multipart body without a boundary") {
        val endpoint =
          Endpoint(POST / "test-form")
            .in[Chunk[Byte]]("file")
            .out[Chunk[Byte]]
            .implementPurely(bytes => bytes)

        for {
          bytes    <- Random.nextBytes(1024)
          boundary <- Boundary.randomUUID
          form = Form(FormField.binaryField("file", bytes, MediaType.application.`octet-stream`))
          multipartBytes <- form.multipartBytes(boundary).runCollect
          request = Request
            .post(URL.decode("/test-form").toOption.get, Body.fromChunk(multipartBytes))
            .addHeader(Header.ContentType(MediaType.multipart.`form-data`))
          result   <- endpoint.toRoutes.runZIO(request).exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
          body     <- response.body.asString.orDie
        } yield assertTrue(
          response.status == Status.BadRequest,
          body.contains("boundary"),
        )
      },
      test("empty body with a multipart content type gets a bad request") {
        val endpoint =
          Endpoint(POST / "test-form")
            .in[Chunk[Byte]]("file")
            .out[Chunk[Byte]]
            .implementPurely(bytes => bytes)

        for {
          boundary <- Boundary.randomUUID
          request = Request
            .post(URL.decode("/test-form").toOption.get, Body.empty)
            .addHeader(Header.ContentType(MediaType.multipart.`form-data`, Some(boundary)))
          result   <- endpoint.toRoutes.runZIO(request).exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
          body     <- response.body.asString.orDie
        } yield assertTrue(
          response.status == Status.BadRequest,
          body.contains("boundary"),
        )
      },
      test("single streaming input gets decoded from a multipart body") {
        val endpoint =
          Endpoint(POST / "test-form")
            .inStream[Byte]("file")
            .out[Long]
            .implement(stream => stream.runCount)

        for {
          bytes    <- Random.nextBytes(1024)
          boundary <- Boundary.randomUUID
          form = Form(FormField.binaryField("file", bytes, MediaType.application.`octet-stream`))
          result   <- endpoint.toRoutes
            .runZIO(Request.post(URL.decode("/test-form").toOption.get, Body.fromMultipartForm(form, boundary)))
            .exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
          body     <- response.body.asString.orDie
        } yield assertTrue(
          response.status == Status.Ok,
          body == bytes.length.toString,
        )
      },
      test("multiple inputs get decoded from a multipart/mixed body") {
        val endpoint =
          Endpoint(POST / "test-form")
            .in[String]("title")
            .in[String]("author")
            .out[String]
            .implementPurely { case (title, author) => s"$title/$author" }

        for {
          boundary <- Boundary.randomUUID
          form = Form(
            FormField.simpleField("title", "The Title"),
            FormField.simpleField("author", "John Doe"),
          )
          bytes <- form.multipartBytes(boundary).runCollect
          request = Request.post(
            URL.decode("/test-form").toOption.get,
            Body.fromChunk(bytes).contentType(Body.ContentType(MediaType.multipart.`mixed`, Some(boundary))),
          )
          result   <- endpoint.toRoutes.runZIO(request).exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
          body     <- response.body.asString.orDie
        } yield assertTrue(
          response.status == Status.Ok,
          body == "\"The Title/John Doe\"",
        )
      },
      test("single input gets decoded from a non-multipart body") {
        val endpoint =
          Endpoint(POST / "test-form")
            .in[Chunk[Byte]]("file")
            .out[Int]
            .implementPurely(_.length)

        val bytes = Chunk.fromArray("raw body".getBytes)

        for {
          result   <- endpoint.toRoutes
            .runZIO(
              Request.post(
                URL.decode("/test-form").toOption.get,
                Body.fromChunk(bytes).contentType(MediaType.application.`octet-stream`),
              ),
            )
            .exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
          body     <- response.body.asString.orDie
        } yield assertTrue(
          response.status == Status.Ok,
          body == bytes.length.toString,
        )
      },
      test("multiple inputs reject a non-multipart body") {
        val endpoint =
          Endpoint(POST / "test-form")
            .in[String]("title")
            .in[String]("author")
            .out[String]
            .implementPurely { case (title, author) => s"$title/$author" }

        for {
          result   <- endpoint.toRoutes
            .runZIO(
              Request.post(
                URL.decode("/test-form").toOption.get,
                Body
                  .fromString("""{"title":"The Title","author":"John Doe"}""")
                  .contentType(MediaType.application.json),
              ),
            )
            .exit
          response <- result match {
            case Exit.Success(value) => ZIO.succeed(value)
            case Exit.Failure(cause) =>
              cause.failureOrCause match {
                case Left(response) => ZIO.succeed(response)
                case Right(cause)   => ZIO.failCause(cause)
              }
          }
        } yield assertTrue(response.status == Status.BadRequest)
      },
      test("multipart input/output roundtrip check") {
        check(Gen.chunkOfBounded(2, 8)(formField)) { rawFields =>
          // Ensure all effective field names (used by both the endpoint codec and the
          // form) are unique. The endpoint codec's indexByName is built with .toMap which
          // silently drops duplicates, causing "Missing multipart/form-data field" errors.
          // Effective name = explicit name if present, or "field{idx}" for unnamed fields.
          val fields   = {
            val seen = scala.collection.mutable.Set.empty[String]
            rawFields.zipWithIndex.map { case ((ff, schema, name, isStreaming), idx) =>
              val effectiveName = name.getOrElse(s"field$idx")
              if (seen.add(effectiveName)) {
                (ff, schema, name, isStreaming)
              } else {
                // Collision detected: make both the codec name and form field name unique
                val uniqueName = s"${effectiveName}_$idx"
                seen.add(uniqueName)
                (ff.name(uniqueName), schema, Some(uniqueName), isStreaming)
              }
            }
          }
          val endpoint =
            fields.foldLeft(
              Endpoint(POST / "test-form")
                .copy(output = HttpCodec.status(Status.Ok))
                .asInstanceOf[Endpoint[Any, Any, Any, Any, AuthType.None]],
            ) { case (ep, (ff, schema, name, isStreaming)) =>
              if (isStreaming)
                name match {
                  case Some(name) =>
                    ep.copy(
                      input = (ep.input ++ HttpCodec.binaryStream(name, ff.contentType))
                        .asInstanceOf[HttpCodec[HttpCodecType.RequestType, Any]],
                      output = (ep.output ++ HttpCodec
                        .binaryStream(name, ff.contentType))
                        .asInstanceOf[HttpCodec[HttpCodecType.ResponseType, Any]],
                    )
                  case None       =>
                    ep.copy(
                      input = (ep.input ++ HttpCodec.binaryStream(ff.contentType))
                        .asInstanceOf[HttpCodec[HttpCodecType.RequestType, Any]],
                      output = (ep.output ++ HttpCodec.binaryStream(ff.contentType))
                        .asInstanceOf[HttpCodec[HttpCodecType.ResponseType, Any]],
                    )
                }
              else
                name match {
                  case Some(name) =>
                    ep.copy(
                      input = (ep.input ++ HttpCodec.content(name, ff.contentType)(HttpContentCodec.fromSchema(schema)))
                        .asInstanceOf[HttpCodec[HttpCodecType.RequestType, Any]],
                      output =
                        (ep.output ++ HttpCodec.content(name, ff.contentType)(HttpContentCodec.fromSchema(schema)))
                          .asInstanceOf[HttpCodec[HttpCodecType.ResponseType, Any]],
                    )
                  case None       =>
                    ep.copy(
                      input = (ep.input ++ HttpCodec.content(ff.contentType)(HttpContentCodec.fromSchema(schema)))
                        .asInstanceOf[HttpCodec[HttpCodecType.RequestType, Any]],
                      output = (ep.output ++ HttpCodec.content(ff.contentType)(HttpContentCodec.fromSchema(schema)))
                        .asInstanceOf[HttpCodec[HttpCodecType.ResponseType, Any]],
                    )
                }
            }
          val route    =
            endpoint.implementHandler(Handler.identity[Any])

          val form =
            Form(
              fields.map(_._1).zipWithIndex.map { case (field, idx) =>
                if (field.name.isEmpty) field.name(s"field$idx") else field
              },
            )

          for {
            boundary   <- Boundary.randomUUID
            result     <- route.toRoutes
              .runZIO(
                Request.post(URL.decode("/test-form").toOption.get, Body.fromMultipartForm(form, boundary)),
              )
              .exit
            response   <- result match {
              case Exit.Success(value) => ZIO.succeed(value)
              case Exit.Failure(cause) =>
                cause.failureOrCause match {
                  case Left(response) => ZIO.succeed(response)
                  case Right(cause)   => ZIO.failCause(cause)
                }
            }
            resultForm <- response.body.asMultipartForm.orDie
            mediaType = response.header(Header.ContentType).map(_.mediaType)

            normalizedIn  <- ZIO.foreach(form.formData) { field =>
              field.asChunk.map(field.name -> _)
            }
            normalizedOut <- ZIO.foreach(resultForm.formData) { field =>
              field.asChunk.map(field.name -> _)
            }
          } yield assertTrue(
            mediaType == Some(MediaType.multipart.`form-data`),
            normalizedIn == normalizedOut,
          )
        }
      },
      test("override default content type if set explicitly") {
        import zio._
        import zio.http._
        import zio.http.codec._
        import zio.schema.DeriveSchema.gen
        import zio.stream.ZStream

        val endpoint: Endpoint[Int, Int, ZNothing, (Book, ZStream[Any, Nothing, Byte]), AuthType.None] =
          Endpoint(RoutePattern.GET / "books" / PathCodec.int("id"))
            .outCodec(
              HttpCodec.content[Book]("book", MediaType.application.`json`) ++
                HttpCodec.binaryStream("file", MediaType.application.`octet-stream`) ++
                HeaderCodec.contentType.expect(Header.ContentType(MediaType.multipart.`mixed`)),
            )
        for {
          result <- (endpoint
            .implementPurely(_ =>
              (Book("John's Book", List("John Doe")), ZStream.from(Chunk.fromArray("the book file".getBytes))),
            )
            .toRoutes @@ Middleware.debug).run(path = Path.root / "books" / "123")
        } yield assertTrue(
          result.status == Status.Ok,
          result.headers.getAll(Header.ContentType).map(_.mediaType) == Chunk(MediaType.multipart.`mixed`),
        )
      },
    ),
  )

  case class Book(title: String, authors: List[String])
  object Book {
    implicit val schema: Schema[Book] = DeriveSchema.gen[Book]
  }
}
