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

import java.nio.charset.StandardCharsets

import zio.blocks.chunk.{Chunk, ChunkBuilder}
import zio.blocks.maybe.Maybe
import zio.blocks.streams.Stream
import zio.test._

import zio.http.internal.MultipartParser

object MultipartFormSpec extends ZIOSpecDefault {

  private val BoundaryValue    = "test-boundary-123"
  private val BoundaryValueObj = Boundary(BoundaryValue)

  private def utf8(s: String): Chunk[Byte] = Chunk.fromArray(s.getBytes(StandardCharsets.UTF_8))

  private def rawPart(
    boundary: String,
    headers: String,
    body: Chunk[Byte],
  ): Chunk[Byte] =
    utf8("--" + boundary + "\r\n" + headers + "\r\n") ++ body ++ utf8("\r\n")

  private def rawClosing(boundary: String): Chunk[Byte] = utf8("--" + boundary + "--\r\n")

  private def formOf(result: Either[MultipartError, MultipartForm]): MultipartForm =
    result match {
      case Right(form) => form
      case Left(error) => throw new AssertionError("Expected decoded form but got: " + error)
    }

  private def parserChunks(
    raw: Chunk[Byte],
    chunks: Seq[Int],
    limits: MultipartLimits = MultipartLimits.Default,
  ): Either[MultipartError, MultipartForm] = {
    val parser = new MultipartParser(BoundaryValue, limits)
    val events = ChunkBuilder.make[Either[MultipartError, MultipartPart]]()
    var offset = 0
    var c      = 0
    while (c < chunks.length) {
      val size  = chunks(c)
      val until = math.min(raw.length, offset + size)
      if (until > offset) {
        val slice = raw.slice(offset, until)
        events ++= parser.feedChunk(slice)
      }
      offset = until
      c += 1
    }
    if (offset < raw.length) events ++= parser.feedChunk(raw.slice(offset, raw.length))
    events ++= parser.finish()

    val parts                 = ChunkBuilder.make[MultipartPart]()
    var error: MultipartError = null
    val built                 = events.result()
    var i                     = 0
    while (i < built.length && error == null) {
      built(i) match {
        case Right(part) => parts += part
        case Left(err)   => error = err
      }
      i += 1
    }
    if (error != null) Left(error) else Right(MultipartForm(parts.result()))
  }

  private val BinaryPayload: Chunk[Byte] =
    Chunk.fromArray(
      Array[Byte](0, 1, 2, 3, -1, 127, 13, 10, 'x'.toByte, '-'.toByte, '-'.toByte, 'b'.toByte),
    ) ++ utf8("\r\n--test-boundary-123X-not-a-boundary") ++ utf8("\r\n--test-boundary-123-not-a-delimiter")

  private val sampleRaw: Chunk[Byte] = {
    val preamble = utf8("preamble ignored\r\n")
    val title    =
      rawPart(
        BoundaryValue,
        "Content-Disposition: form-data; name=\"title\"\r\nContent-Type: text/plain; charset=UTF-8\r\n",
        utf8("hello world"),
      )
    val empty    =
      rawPart(
        BoundaryValue,
        "Content-Disposition: form-data; name=\"empty\"\r\nContent-Type: text/plain\r\n",
        Chunk.empty,
      )
    val file     =
      rawPart(
        BoundaryValue,
        "Content-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\n" +
          "Content-Type: application/octet-stream\r\nX-Custom: yes\r\n",
        BinaryPayload,
      )
    preamble ++ title ++ empty ++ file ++ rawClosing(BoundaryValue) ++ utf8("epilogue ignored")
  }

  override def spec: Spec[TestEnvironment, Any] =
    suite("MultipartFormSpec")(
      suite("encode/decode round trip")(
        test("text and binary parts round-trip with headers, filename and content type") {
          val form    = MultipartForm(
            Chunk(
              MultipartPart.Text("field", "value"),
              MultipartPart.Simple("simple", "plain"),
              MultipartPart.Binary(
                "upload",
                BinaryPayload,
                ContentType.`application/octet-stream`,
                Maybe.present("data.bin"),
                Headers("x-file-id" -> "42"),
              ),
            ),
          )
          val body    = MultipartForm.encode(form, BoundaryValueObj)
          val decoded = formOf(MultipartForm.decode(body))
          val field   = decoded.parts(0)
          val simple  = decoded.parts(1)
          val file    = decoded.parts(2)
          assertTrue(
            body.contentType.render == "multipart/form-data; boundary=" + BoundaryValue,
            decoded.parts.length == 3,
            field.name == "field",
            field.valueString == Maybe.present("value"),
            field.contentType.render == "text/plain",
            simple.name == "simple",
            simple.valueString == Maybe.present("plain"),
            file.name == "upload",
            file.filename == Maybe.present("data.bin"),
            file.contentType == ContentType.`application/octet-stream`,
            file.dataBytes == Maybe.present(BinaryPayload),
            file.headers.rawGet("x-file-id") == Maybe.present("42"),
          )
        },
        test("empty form encodes and decodes to an empty form") {
          val form    = MultipartForm.empty
          val body    = MultipartForm.encode(form, BoundaryValueObj)
          val decoded = formOf(MultipartForm.decode(body))
          assertTrue(decoded.isEmpty, decoded.parts.isEmpty)
        },
        test("multiple files and an empty text value are preserved") {
          val file1   = Chunk.fromArray(Array[Byte](1, 2, 3, 4))
          val file2   = Chunk.fromArray(Array[Byte](5, 6, 7))
          val form    = MultipartForm(
            Chunk(
              MultipartPart.Text("empty", ""),
              MultipartPart.Binary("first", file1, filename = Maybe.present("one.bin")),
              MultipartPart.Binary("second", file2, filename = Maybe.present("two.bin")),
            ),
          )
          val decoded = formOf(MultipartForm.decode(MultipartForm.encode(form, BoundaryValueObj)))
          assertTrue(
            decoded.parts.length == 3,
            decoded.getText("empty") == Maybe.present(""),
            decoded.getAll("first").length == 1,
            decoded.parts(1).filename == Maybe.present("one.bin"),
            decoded.parts(1).dataBytes == Maybe.present(file1),
            decoded.parts(2).filename == Maybe.present("two.bin"),
            decoded.parts(2).dataBytes == Maybe.present(file2),
          )
        },
        test("Body.fromMultipartForm and body.asMultipartForm extensions work") {
          val form    = MultipartForm(Chunk(MultipartPart.Text("a", "b")))
          val body    = Body.fromMultipartForm(form, BoundaryValueObj)
          val decoded = body.asMultipartForm
          assertTrue(
            decoded.isRight,
            decoded.toOption.exists(_.getText("a") == Maybe.present("b")),
          )
        },
      ),
      suite("raw parser")(
        test("handles preamble, epilogue, empty values, custom headers and false boundary candidates") {
          val decoded = formOf(MultipartForm.decode(sampleRaw, BoundaryValueObj))
          val title   = decoded.parts(0)
          val empty   = decoded.parts(1)
          val file    = decoded.parts(2)
          assertTrue(
            decoded.parts.length == 3,
            title.name == "title",
            title.valueString == Maybe.present("hello world"),
            empty.name == "empty",
            empty.valueString == Maybe.present(""),
            file.name == "file",
            file.filename == Maybe.present("a.bin"),
            file.headers.rawGet("x-custom") == Maybe.present("yes"),
            file.dataBytes == Maybe.present(BinaryPayload),
          )
        },
        test("decodes ISO-8859-1 text using the part charset") {
          val latin1  = Chunk.fromArray("caf\u00e9".getBytes(StandardCharsets.ISO_8859_1))
          val raw     =
            rawPart(
              BoundaryValue,
              "Content-Disposition: form-data; name=\"latin\"; filename=\"note.txt\"\r\n" +
                "Content-Type: text/plain; charset=ISO-8859-1\r\n",
              latin1,
            ) ++ rawClosing(BoundaryValue)
          val decoded = formOf(MultipartForm.decode(raw, BoundaryValueObj))
          val part    = decoded.parts(0)
          assertTrue(
            part match {
              case text: MultipartPart.Text => text.value == "caf\u00e9"
              case _                        => false
            },
          )
        },
        test("handles a quoted boundary parameter from the Content-Type header") {
          val rawBody = rawPart(
            "quoted-boundary-1",
            "Content-Disposition: form-data; name=\"a\"\r\nContent-Type: text/plain\r\n",
            utf8("quoted"),
          ) ++ rawClosing("quoted-boundary-1")
          val body    = Body.fromChunk(rawBody)
          val request = Request
            .post(URL.root, body)
            .addHeader("content-type", "multipart/form-data; boundary=\"quoted-boundary-1\"")
          val decoded = request.asMultipartForm
          assertTrue(
            decoded.isRight,
            decoded.toOption.exists(_.getText("a") == Maybe.present("quoted")),
          )
        },
        test("encodes and decodes a boundary value that needs quoting") {
          val boundary = Boundary("boundary with space")
          val form     = MultipartForm(Chunk(MultipartPart.Text("k", "v")))
          val body     = MultipartForm.encode(form, boundary)
          val decoded  = formOf(MultipartForm.decode(body))
          assertTrue(
            body.contentType.render.contains("boundary=\"boundary with space\""),
            decoded.getText("k") == Maybe.present("v"),
          )
        },
        test("every two-chunk split, including inside boundary lines, produces the same form") {
          var allOk = true
          val len   = sampleRaw.length
          var split = 0
          while (split <= len) {
            val result = parserChunks(sampleRaw, Seq(split, len - split))
            result match {
              case Right(form) =>
                if (form.parts.length != 3 || form.parts(0).valueString != Maybe.present("hello world")) allOk = false
              case Left(_)     =>
                allOk = false
            }
            split += 1
          }
          assertTrue(allOk)
        },
        test("single-byte chunks parse identically") {
          val result = parserChunks(sampleRaw, Seq.fill(sampleRaw.length)(1))
          assertTrue(result.isRight, result.toOption.exists(_.parts.length == 3))
        },
      ),
      suite("streaming parser")(
        test("decodeStream yields all parts with typed errors absent") {
          val result = MultipartForm.decodeStream(Stream.fromChunk(sampleRaw), BoundaryValueObj).runCollect
          assertTrue(
            result.isRight,
            result.toOption.exists(parts =>
              parts.length == 3 &&
                parts(0).valueString == Maybe.present("hello world") &&
                parts(2).dataBytes == Maybe.present(BinaryPayload),
            ),
          )
        },
        test("body.asMultipartFormStream uses the body content type boundary") {
          val form = MultipartForm(Chunk(MultipartPart.Text("a", "b")))
          val body = MultipartForm.encode(form, BoundaryValueObj)
          val res  = body.asMultipartFormStream.runCollect
          assertTrue(res.isRight, res.toOption.exists(parts => parts.length == 1 && parts(0).name == "a"))
        },
        test("decodeStream emits the first part before the whole input is pulled") {
          val first    = rawPart(
            BoundaryValue,
            "Content-Disposition: form-data; name=\"first\"\r\nContent-Type: text/plain\r\n",
            utf8("one"),
          )
          val large    = rawPart(
            BoundaryValue,
            "Content-Disposition: form-data; name=\"second\"\r\nContent-Type: application/octet-stream\r\n",
            Chunk.fill(20000)('z'.toByte),
          )
          val raw      = first ++ large ++ rawClosing(BoundaryValue)
          var pulled   = 0
          val iterator = new Iterator[Byte] {
            private var index    = 0
            def hasNext: Boolean = index < raw.length
            def next(): Byte     = {
              pulled += 1
              val b = raw(index)
              index += 1
              b
            }
          }
          val result   = MultipartForm
            .decodeStream(Stream.fromIterator(iterator), BoundaryValueObj)
            .take(1)
            .runCollect
          assertTrue(
            result.isRight,
            result.toOption.exists(parts => parts.length == 1 && parts(0).name == "first"),
            pulled < raw.length,
          )
        },
        test("decodeStream reports Incomplete as a typed error") {
          val raw    = utf8("--" + BoundaryValue + "\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\nvalue")
          val result = MultipartForm.decodeStream(Stream.fromChunk(raw), BoundaryValueObj).runCollect
          assertTrue(result == Left(MultipartError.Incomplete("body ended before the closing boundary")))
        },
        test("decodeStream buffers each part and never emits StreamingBinary") {
          val raw    = rawPart(
            BoundaryValue,
            "Content-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\n" +
              "Content-Type: application/octet-stream\r\n",
            BinaryPayload,
          ) ++ rawClosing(BoundaryValue)
          val result = MultipartForm.decodeStream(Stream.fromChunk(raw), BoundaryValueObj).runCollect
          assertTrue(
            result.toOption.exists { parts =>
              parts.length == 1 &&
              (parts(0) match {
                case binary: MultipartPart.Binary => binary.dataBytes == Maybe.present(BinaryPayload)
                case _                            => false
              }) &&
              !parts(0).isInstanceOf[MultipartPart.StreamingBinary]
            },
          )
        },
      ),
      suite("error handling")(
        test("missing boundary returns MissingBoundary") {
          val body   = Body.fromChunk(sampleRaw)
          val result = MultipartForm.decode(body)
          assertTrue(result == Left(MultipartError.MissingBoundary))
        },
        test("request without boundary returns MissingBoundary") {
          val request = Request
            .post(URL.root, Body.fromChunk(sampleRaw))
            .addHeader("content-type", "multipart/form-data")
          val result  = request.asMultipartForm
          assertTrue(result == Left(MultipartError.MissingBoundary))
        },
        test("body without a boundary delimiter is Malformed") {
          val result = MultipartForm.decode(Body.fromChunk(utf8("not a multipart body")), BoundaryValueObj)
          assertTrue(result match {
            case Left(_: MultipartError.Malformed) => true
            case _                                 => false
          })
        },
        test("body ending inside headers is Incomplete") {
          val raw    = utf8("--" + BoundaryValue + "\r\nContent-Disposition: form-data; name=\"a\"")
          val result = MultipartForm.decode(raw, BoundaryValueObj)
          assertTrue(result match {
            case Left(_: MultipartError.Incomplete) => true
            case _                                  => false
          })
        },
        test("header line without a colon is InvalidPartHeader") {
          val raw    =
            utf8("--" + BoundaryValue + "\r\nThis is not a header\r\n\r\nvalue\r\n--" + BoundaryValue + "--\r\n")
          val result = MultipartForm.decode(raw, BoundaryValueObj)
          assertTrue(result match {
            case Left(_: MultipartError.InvalidPartHeader) => true
            case _                                         => false
          })
        },
        test("missing Content-Disposition is InvalidPartHeader") {
          val raw    =
            utf8("--" + BoundaryValue + "\r\nContent-Type: text/plain\r\n\r\nvalue\r\n--" + BoundaryValue + "--\r\n")
          val result = MultipartForm.decode(raw, BoundaryValueObj)
          assertTrue(result match {
            case Left(_: MultipartError.InvalidPartHeader) => true
            case _                                         => false
          })
        },
        test("Content-Disposition without a name is InvalidPartHeader") {
          val raw    =
            utf8(
              "--" + BoundaryValue + "\r\nContent-Disposition: form-data\r\n\r\nvalue\r\n--" + BoundaryValue + "--\r\n",
            )
          val result = MultipartForm.decode(raw, BoundaryValueObj)
          assertTrue(result match {
            case Left(_: MultipartError.InvalidPartHeader) => true
            case _                                         => false
          })
        },
        test("invalid part Content-Type is InvalidPartHeader") {
          val raw    =
            utf8(
              "--" + BoundaryValue + "\r\nContent-Disposition: form-data; name=\"a\"\r\nContent-Type: bogus\r\n\r\n" +
                "value\r\n--" + BoundaryValue + "--\r\n",
            )
          val result = MultipartForm.decode(raw, BoundaryValueObj)
          assertTrue(result match {
            case Left(_: MultipartError.InvalidPartHeader) => true
            case _                                         => false
          })
        },
      ),
      suite("limits")(
        test("maxParts rejects a form with more parts") {
          val form   = MultipartForm(
            Chunk(
              MultipartPart.Text("a", "1"),
              MultipartPart.Text("b", "2"),
            ),
          )
          val body   = MultipartForm.encode(form, BoundaryValueObj)
          val result = MultipartForm.decode(body, MultipartLimits(maxParts = 1))
          assertTrue(result match {
            case Left(MultipartError.ExceededLimits("parts", _, 1L)) => true
            case _                                                   => false
          })
        },
        test("maxPartSizeBytes rejects a larger part") {
          val form   = MultipartForm(Chunk(MultipartPart.Text("a", "12345")))
          val body   = MultipartForm.encode(form, BoundaryValueObj)
          val result = MultipartForm.decode(body, MultipartLimits(maxPartSizeBytes = 4L))
          assertTrue(result match {
            case Left(MultipartError.ExceededLimits("part-size", _, 4L)) => true
            case _                                                       => false
          })
        },
        test("maxPartHeaderBytes rejects oversized headers") {
          val form   = MultipartForm(
            Chunk(
              MultipartPart.Text(
                "a",
                "1",
                headers = Headers("x-long-header" -> ("x" * 200)),
              ),
            ),
          )
          val body   = MultipartForm.encode(form, BoundaryValueObj)
          val result = MultipartForm.decode(body, MultipartLimits(maxPartHeaderBytes = 64))
          assertTrue(result match {
            case Left(MultipartError.ExceededLimits("part-headers", _, 64L)) => true
            case _                                                           => false
          })
        },
        test("maxPreambleBytes rejects an oversized preamble") {
          val raw    =
            utf8("p" * 512) ++ rawPart(
              BoundaryValue,
              "Content-Disposition: form-data; name=\"a\"\r\n\r\n",
              utf8("v"),
            ) ++ rawClosing(BoundaryValue)
          val result = MultipartForm.decode(raw, BoundaryValueObj, MultipartLimits(maxPreambleBytes = 64))
          assertTrue(result match {
            case Left(MultipartError.ExceededLimits("preamble", _, 64L)) => true
            case _                                                       => false
          })
        },
        test("invalid limits fail fast in the constructor") {
          def rejects(limits: => MultipartLimits): Boolean =
            try {
              limits
              false
            } catch {
              case _: IllegalArgumentException => true
            }
          assertTrue(
            rejects(MultipartLimits(maxParts = -1)),
            rejects(MultipartLimits(maxPartSizeBytes = -1L)),
            rejects(MultipartLimits(maxPartHeaderBytes = 0)),
            rejects(MultipartLimits(maxPreambleBytes = -1)),
          )
        },
        test("streaming body over maxPartSizeBytes is rejected without materializing the full body") {
          val prefix   = utf8(
            "--" + BoundaryValue + "\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n",
          )
          val total    = 2 * 1024 * 1024
          val throwAt  = 1024 * 1024
          var pulled   = 0
          val iterator = new Iterator[Byte] {
            private var index    = 0
            def hasNext: Boolean = index < total
            def next(): Byte     = {
              if (pulled >= throwAt) throw new RuntimeException("body was materialized")
              pulled += 1
              val b =
                if (index < prefix.length) prefix(index)
                else if (index == prefix.length) '\r'.toByte
                else if (index == prefix.length + 1) '\n'.toByte
                else 'z'.toByte
              index += 1
              b
            }
          }
          val body     = Body.fromStream(Stream.fromIterator(iterator))
          val result   = MultipartForm.decode(body, BoundaryValueObj, MultipartLimits(maxPartSizeBytes = 16L))
          assertTrue(
            result match {
              case Left(MultipartError.ExceededLimits("part-size", _, 16L)) => true
              case _                                                        => false
            },
            pulled < throwAt,
          )
        },
      ),
      suite("encode boundary validation")(
        test("rejects empty, CR and LF boundaries before encoding") {
          val form                                 = MultipartForm(Chunk(MultipartPart.Text("a", "b")))
          def rejects(boundary: Boundary): Boolean =
            try {
              MultipartForm.encode(form, boundary)
              false
            } catch {
              case error: IllegalArgumentException => error.getMessage.nonEmpty
            }
          assertTrue(
            rejects(Boundary("")),
            rejects(Boundary("\"\"")),
            rejects(Boundary("bad\r\nboundary")),
            rejects(Boundary("bad\nboundary")),
            rejects(Boundary("bad\rboundary")),
          )
        },
        test("normalizes a quoted boundary before encoding") {
          val form    = MultipartForm(Chunk(MultipartPart.Text("a", "b")))
          val body    = MultipartForm.encode(form, Boundary("\"quoted-boundary\""))
          val decoded = formOf(MultipartForm.decode(body))
          assertTrue(
            body.contentType.render.contains("boundary=quoted-boundary"),
            decoded.getText("a") == Maybe.present("b"),
          )
        },
      ),
    )
}
