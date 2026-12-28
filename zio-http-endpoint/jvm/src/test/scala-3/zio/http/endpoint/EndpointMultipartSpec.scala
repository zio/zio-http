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
import zio.http.testkit.InProcessDispatcher

import zio.test.*

import zio.blocks.chunk.Chunk
import zio.blocks.docs.Doc
import zio.blocks.endpoint.{AuthType, Endpoint, HttpCodec, RoutePattern}
import zio.blocks.maybe.Maybe
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.Schema

import zio.http.{
  Body,
  ContentType,
  Headers,
  Method,
  MultipartForm,
  MultipartLimits,
  MultipartPart,
  Path,
  Request,
  Status,
  URL,
  Version,
}

object EndpointMultipartSpec extends ZIOSpecDefault {

  private val multipartFormData = MediaType("multipart", "form-data")
  private val multipartType     = ContentType(multipartFormData)

  private def isMultipartFormData(mediaType: MediaType): Boolean =
    mediaType.mainType.equalsIgnoreCase("multipart") && mediaType.subType.equalsIgnoreCase("form-data")

  private val multipartFormSchema: Schema[MultipartForm] =
    Schema[Unit].transform[MultipartForm](
      _ => MultipartForm.empty,
      _ => (),
    )

  final case class Upload(
    title: String,
    count: Int,
    active: Boolean,
    notes: Option[String],
    file: Chunk[Byte],
  ) derives Schema

  final case class ArrayUpload(label: String, data: Array[Byte]) derives Schema

  final case class MaybeUpload(title: String, tag: Maybe[String]) derives Schema

  final case class Address(city: String, zip: Int) derives Schema

  final case class Person(name: String, address: Address) derives Schema

  final case class WithPart(meta: String, upload: MultipartPart)

  final case class AllPrimitives(
    offsetDateTime: java.time.OffsetDateTime,
    offsetTime: java.time.OffsetTime,
    zonedDateTime: java.time.ZonedDateTime,
    duration: java.time.Duration,
    period: java.time.Period,
    year: java.time.Year,
    yearMonth: java.time.YearMonth,
    month: java.time.Month,
    monthDay: java.time.MonthDay,
    dayOfWeek: java.time.DayOfWeek,
    zoneId: java.time.ZoneId,
    zoneOffset: java.time.ZoneOffset,
    currency: java.util.Currency,
  ) derives Schema

  object WithPart {
    private val partSchema: Schema[MultipartPart] =
      Schema[Unit].transform[MultipartPart](
        _ => MultipartPart.Simple("unused", ""),
        _ => (),
      )

    implicit val schema: Schema[WithPart] = {
      implicit val ps: Schema[MultipartPart] = partSchema
      Schema.derived[WithPart]
    }
  }

  private val uploadEndpoint: Endpoint[Unit, Upload, String, Upload, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "upload")
    val inputCodec  = HttpCodec.requestBody(Schema[Upload], Chunk(multipartFormData))
    val errorCodec  = HttpCodec.responseBody(Schema[String])
    val outputCodec = HttpCodec.responseBody(Schema[Upload], Chunk(multipartFormData))
    Endpoint(route, inputCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val uploadRoute = uploadEndpoint.implement[EndpointResultHandler.Id] { (upload: Upload) =>
    if (upload.title.isEmpty) "title required"
    else upload.copy(title = upload.title.toUpperCase)
  }

  private val arrayUploadEndpoint: Endpoint[Unit, ArrayUpload, String, ArrayUpload, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "array-upload")
    val inputCodec  = HttpCodec.requestBody(Schema[ArrayUpload], Chunk(multipartFormData))
    val errorCodec  = HttpCodec.responseBody(Schema[String])
    val outputCodec = HttpCodec.responseBody(Schema[ArrayUpload], Chunk(multipartFormData))
    Endpoint(route, inputCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val nestedEndpoint: Endpoint[Unit, Person, String, Person, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "nested")
    val inputCodec  = HttpCodec.requestBody(Schema[Person], Chunk(multipartFormData))
    val errorCodec  = HttpCodec.responseBody(Schema[String])
    val outputCodec = HttpCodec.responseBody(Schema[Person], Chunk(multipartFormData))
    Endpoint(route, inputCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val withPartEndpoint: Endpoint[Unit, WithPart, String, WithPart, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "with-part")
    val inputCodec  = HttpCodec.requestBody(WithPart.schema, Chunk(multipartFormData))
    val errorCodec  = HttpCodec.responseBody(Schema[String])
    val outputCodec = HttpCodec.responseBody(WithPart.schema, Chunk(multipartFormData))
    Endpoint(route, inputCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val formEndpoint: Endpoint[Unit, MultipartForm, String, MultipartForm, AuthType.None.type] = {
    val route       = RoutePattern(Method.POST, Path.root / "form")
    val inputCodec  = HttpCodec.requestBody(multipartFormSchema, Chunk(multipartFormData))
    val errorCodec  = HttpCodec.responseBody(Schema[String])
    val outputCodec = HttpCodec.responseBody(multipartFormSchema, Chunk(multipartFormData))
    Endpoint(route, inputCodec, errorCodec, outputCodec, AuthType.None, Doc.empty)
  }

  private val formRoute = formEndpoint.implement[EndpointResultHandler.Id] { (form: MultipartForm) => form }

  private val fileBytes: Chunk[Byte] =
    Chunk.fromArray(Array[Byte](0, 1, 2, -1, 10, 13, 65, 66, 67))

  private def formRequest(path: Path, form: MultipartForm, boundary: String = "test-boundary-123"): Request =
    Request(
      method = Method.POST,
      url = URL.fromPath(path),
      headers = Headers.empty,
      body = MultipartForm.encode(form, zio.http.Boundary(boundary)),
      version = Version.`HTTP/1.1`,
    )

  private def uploadForm(
    title: String = "report",
    notes: Option[String] = Some("note"),
    includeCount: Boolean = true,
  ): MultipartForm = {
    val parts = List.newBuilder[MultipartPart]
    parts += MultipartPart.Simple("title", title)
    if (includeCount) parts += MultipartPart.Simple("count", "3")
    parts += MultipartPart.Simple("active", "true")
    notes.foreach(value => parts += MultipartPart.Simple("notes", value))
    parts += MultipartPart.Binary("file", fileBytes)
    parts += MultipartPart.Simple("extra", "ignored")
    MultipartForm(Chunk.fromIterable(parts.result()))
  }

  private val uploadValue = Upload("report", 3, active = true, Some("note"), fileBytes)

  def spec = suite("EndpointMultipart")(
    suite("request decoding")(
      test("decodes text, scalar, optional, binary fields and ignores unknown extra parts") {
        val request = formRequest(Path.root / "upload", uploadForm())
        val result  = EndpointCodec.decodeRequest(uploadEndpoint.input, request)
        assertTrue(result == Right(uploadValue))
      },
      test("omitted optional Option field decodes to None") {
        val request = formRequest(Path.root / "upload", uploadForm(notes = None))
        val result  = EndpointCodec.decodeRequest(uploadEndpoint.input, request)
        assertTrue(result == Right(uploadValue.copy(notes = None)))
      },
      test("Maybe field decodes absent and present and encodes present as a Simple part") {
        val schema      = Schema[MaybeUpload]
        val absentForm  = MultipartForm(Chunk(MultipartPart.Simple("title", "x")))
        val presentForm = MultipartForm(
          Chunk(MultipartPart.Simple("title", "x"), MultipartPart.Simple("tag", "t")),
        )
        val encoded     = EndpointMultipartCodec.encodeForm(schema, MaybeUpload("x", Maybe.present("t")))
        assertTrue(
          EndpointMultipartCodec.decodeForm(schema, absentForm) == Right(MaybeUpload("x", Maybe.absent)),
          EndpointMultipartCodec.decodeForm(schema, presentForm) == Right(MaybeUpload("x", Maybe.present("t"))),
          encoded.exists(_.getText("tag") == Maybe.present("t")),
          encoded.exists(_.parts.exists(part => part.name == "tag" && part.isInstanceOf[MultipartPart.Simple])),
        )
      },
      test("missing required field is a 400 with the field name") {
        val request  = formRequest(Path.root / "upload", uploadForm(includeCount = false))
        val detailed = EndpointCodec.decodeRequestWithStatus(uploadEndpoint.input, request)
        assertTrue(
          detailed.isLeft,
          detailed.left.exists(_.status == Status.BadRequest),
          detailed.left.exists(_.message.contains("count")),
          detailed.left.exists(_.message.contains("Missing multipart field")),
        )
      },
      test("invalid scalar text for a schema field is a 400") {
        val parts    = uploadForm().parts.map { part =>
          if (part.name == "count") MultipartPart.Simple("count", "not-a-number") else part
        }
        val request  = formRequest(Path.root / "upload", MultipartForm(parts))
        val detailed = EndpointCodec.decodeRequestWithStatus(uploadEndpoint.input, request)
        assertTrue(
          detailed.isLeft,
          detailed.left.exists(_.status == Status.BadRequest),
          detailed.left.exists(_.message.contains("count")),
        )
      },
      test("Array[Byte] binary field decodes and encodes as a Binary part") {
        val bytes       = Chunk.fromArray(Array[Byte](9, 8, 7))
        val form        = MultipartForm(
          Chunk(
            MultipartPart.Simple("label", "arr"),
            MultipartPart.Binary("data", bytes),
          ),
        )
        val request     = formRequest(Path.root / "array-upload", form)
        val decoded     = EndpointCodec.decodeRequest(arrayUploadEndpoint.input, request)
        val body        = EndpointCodec.encodeRequestBody(arrayUploadEndpoint.input, ArrayUpload("arr", bytes.toArray))
        val encodedForm = MultipartForm.decode(body).toOption
        assertTrue(
          decoded.exists(value => value.label == "arr" && value.data.toSeq == Seq[Byte](9, 8, 7)),
          encodedForm.exists(_.get("data").toOption.exists {
            case part: MultipartPart.Binary => part.data == bytes
            case _                          => false
          }),
        )
      },
      test("nested case class fields map to dotted part names and round-trip") {
        val value   = Person("Alice", Address("Paris", 75001))
        val body    = EndpointCodec.encodeRequestBody(nestedEndpoint.input, value)
        val form    = MultipartForm.decode(body)
        val names   = form.toOption.map(_.parts.toSeq.map(_.name)).getOrElse(Nil)
        val request = formRequest(Path.root / "nested", form.toOption.getOrElse(MultipartForm.empty))
        val decoded = EndpointCodec.decodeRequest(nestedEndpoint.input, request)
        assertTrue(
          names.contains("name"),
          names.contains("address.city"),
          names.contains("address.zip"),
          decoded == Right(value),
        )
      },
      test("MultipartPart field preserves filename, content type and headers") {
        val contentType = ContentType(MediaType("image", "png"))
        val filePart    = MultipartPart.Binary(
          "upload",
          fileBytes,
          contentType,
          Maybe.present("logo.png"),
          Headers("x-file-id" -> "42"),
        )
        val form        = MultipartForm(Chunk(MultipartPart.Simple("meta", "v1"), filePart))
        val request     = formRequest(Path.root / "with-part", form)
        val decoded     = EndpointCodec.decodeRequest(withPartEndpoint.input, request)
        val encodedBody =
          EndpointCodec.encodeRequestBody(withPartEndpoint.input, decoded.toOption.getOrElse(WithPart("", filePart)))
        val encodedPart =
          MultipartForm.decode(encodedBody).toOption.flatMap(_.get("upload").toOption)

        assertTrue(
          decoded.exists {
            case WithPart("v1", part: MultipartPart.Binary) =>
              part.filename == Maybe.present("logo.png") &&
              part.contentType.mediaType.fullType == "image/png" &&
              part.headers.rawGet("x-file-id").toOption == Some("42") &&
              part.data == fileBytes
            case _                                          => false
          },
          encodedPart.exists {
            case part: MultipartPart.Binary =>
              part.filename == Maybe.present("logo.png") &&
              part.contentType.mediaType.fullType == "image/png" &&
              part.headers.rawGet("x-file-id").toOption == Some("42")
            case _                          => false
          },
        )
      },
      test("MultipartForm body passes through unchanged") {
        val form                             = MultipartForm(
          Chunk(
            MultipartPart.Simple("a", "1"),
            MultipartPart.Text("b", "two", ContentType.`text/plain`),
          ),
        )
        val request                          = formRequest(Path.root / "form", form)
        val decoded                          = EndpointCodec.decodeRequest(formEndpoint.input, request)
        val expectedForm                     = MultipartForm.decode(request.body)
        val body                             = EndpointCodec.encodeRequestBody(formEndpoint.input, form)
        val encoded                          = MultipartForm.decode(body).toOption
        def signatures(value: MultipartForm) =
          value.parts.toSeq.map(part => (part.name, part.valueString.toOption))
        assertTrue(
          decoded == expectedForm,
          encoded.exists(value => signatures(value) == signatures(form)),
          encoded.exists(_.parts.length == 2),
        )
      },
      test("temporal, calendar and currency primitives round-trip through text parts") {
        val value  = AllPrimitives(
          offsetDateTime = java.time.OffsetDateTime.parse("2026-05-01T10:15:30+02:00"),
          offsetTime = java.time.OffsetTime.parse("10:15:30+02:00"),
          zonedDateTime = java.time.ZonedDateTime.parse("2026-05-01T10:15:30+02:00[Europe/Paris]"),
          duration = java.time.Duration.parse("PT2H30M"),
          period = java.time.Period.parse("P1Y2M3D"),
          year = java.time.Year.of(2026),
          yearMonth = java.time.YearMonth.of(2026, 5),
          month = java.time.Month.MAY,
          monthDay = java.time.MonthDay.of(5, 1),
          dayOfWeek = java.time.DayOfWeek.FRIDAY,
          zoneId = java.time.ZoneId.of("Europe/Paris"),
          zoneOffset = java.time.ZoneOffset.of("+02:00"),
          currency = java.util.Currency.getInstance("EUR"),
        )
        val schema = Schema[AllPrimitives]
        val round  =
          for {
            form <- EndpointMultipartCodec.encodeForm(schema, value)
            back <- EndpointMultipartCodec.decodeForm(schema, form)
          } yield back
        assertTrue(round == Right(value))
      },
    ),
    suite("multipart errors and limits")(
      test("missing boundary is a 400 with a useful message") {
        val body     = MultipartForm.encode(uploadForm())
        val request  = Request(
          method = Method.POST,
          url = URL.fromPath(Path.root / "upload"),
          headers = Headers("Content-Type" -> "multipart/form-data"),
          body = Body.fromChunk(body.toChunk, ContentType(multipartFormData)),
          version = Version.`HTTP/1.1`,
        )
        val detailed = EndpointCodec.decodeRequestWithStatus(uploadEndpoint.input, request)
        assertTrue(
          detailed.isLeft,
          detailed.left.exists(_.status == Status.BadRequest),
          detailed.left.exists(_.message.contains("Missing multipart boundary")),
        )
      },
      test("malformed multipart body is a 400") {
        val request  = Request(
          method = Method.POST,
          url = URL.fromPath(Path.root / "upload"),
          headers = Headers("Content-Type" -> "multipart/form-data; boundary=abc"),
          body = Body.fromString("not multipart"),
          version = Version.`HTTP/1.1`,
        )
        val detailed = EndpointCodec.decodeRequestWithStatus(uploadEndpoint.input, request)
        assertTrue(
          detailed.isLeft,
          detailed.left.exists(_.status == Status.BadRequest),
          detailed.left.exists(_.message.contains("multipart")),
          detailed.left.exists(_.message.contains("Malformed")),
        )
      },
      test("exceeded multipart limits map to 413 Payload Too Large") {
        val request  = formRequest(Path.root / "upload", uploadForm())
        val detailed =
          EndpointCodec.decodeRequestWithStatus(uploadEndpoint.input, request, MultipartLimits(maxParts = 1))
        assertTrue(
          detailed.isLeft,
          detailed.left.exists(_.status == Status.PayloadTooLarge),
          detailed.left.exists(_.message.contains("parts")),
        )
      },
    ),
    suite("encoding and dispatch")(
      test("encodeRequestBody produces multipart body and buildRequest includes boundary in Content-Type header") {
        val body    = EndpointCodec.encodeRequestBody(uploadEndpoint.input, uploadValue)
        val request = EndpointBridge.buildRequestPublic(uploadEndpoint, (), uploadValue)
        val header  = request.headers.rawGet("Content-Type").toOption
        val form    = MultipartForm.decode(body)
        assertTrue(
          isMultipartFormData(body.contentType.mediaType),
          body.contentType.boundary.toOption.exists(_.value.nonEmpty),
          header.exists(_.contains("multipart/form-data")),
          header.exists(_.contains("boundary=")),
          header.contains(request.body.contentType.render),
          form.exists { decoded =>
            decoded.getText("title") == Maybe.present("report") &&
            decoded.getText("count") == Maybe.present("3") &&
            decoded.getText("active") == Maybe.present("true") &&
            decoded.getText("notes") == Maybe.present("note") &&
            decoded.get("file").toOption.exists {
              case part: MultipartPart.Binary => part.data == fileBytes
              case _                          => false
            }
          },
        )
      },
      test("encodeResponse sets multipart Content-Type with boundary and round-trips response decode") {
        val response = EndpointCodec.encodeResponse(uploadEndpoint.output, uploadValue)
        val header   = response.headers.rawGet("Content-Type").toOption
        assertTrue(
          response.status == Status.Ok,
          isMultipartFormData(response.body.contentType.mediaType),
          header.exists(_.contains("boundary=")),
          header.contains(response.body.contentType.render),
          EndpointCodec.decodeResponse(uploadEndpoint.output, response) == Right(uploadValue),
        )
      },
      test("route dispatch decodes multipart request, runs handler, and encodes multipart response") {
        val request  = formRequest(Path.root / "upload", uploadForm())
        val response = InProcessDispatcher.dispatch(uploadRoute, request)
        assertTrue(
          response.status == Status.Ok,
          response.headers.rawGet("Content-Type").toOption.exists(_.contains("boundary=")),
          EndpointCodec.decodeResponse(uploadEndpoint.output, response) ==
            Right(uploadValue.copy(title = "REPORT")),
        )
      },
      test("route handler error is encoded through the endpoint error codec") {
        val request  = formRequest(Path.root / "upload", uploadForm(title = ""))
        val response = InProcessDispatcher.dispatch(uploadRoute, request)
        assertTrue(
          response.status == Status.BadRequest,
          Schema[String].jsonCodec.decode(response.body.toArray) == Right("title required"),
        )
      },
      test("client .call round-trips a multipart product through request encode and response decode") {
        var captured: Request       = null
        val client                  = new zio.http.Client {
          def send(request: Request) = {
            captured = request
            InProcessDispatcher.dispatch(uploadRoute, request)
          }
        }
        val result: String | Upload = uploadEndpoint.call(client, uploadValue)
        assertTrue(
          result == uploadValue.copy(title = "REPORT"),
          captured.headers.rawGet("Content-Type").toOption.exists(_.contains("boundary=")),
          isMultipartFormData(captured.body.contentType.mediaType),
        )
      },
      test("route handler receives MultipartForm directly and returns it as multipart") {
        val form                             = uploadForm()
        val request                          = formRequest(Path.root / "form", form)
        val response                         = InProcessDispatcher.dispatch(formRoute, request)
        def signatures(value: MultipartForm) =
          value.parts.toSeq.map(part => (part.name, part.valueString.toOption))
        assertTrue(
          response.status == Status.Ok,
          response.headers.rawGet("Content-Type").toOption.exists(_.contains("boundary=")),
          EndpointCodec
            .decodeResponse(formEndpoint.output, response)
            .exists(decoded => signatures(decoded) == signatures(form)),
        )
      },
    ),
  )
}
