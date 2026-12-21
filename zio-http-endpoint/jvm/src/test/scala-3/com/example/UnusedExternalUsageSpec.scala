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
package com.example

import zio.test._

import zio.blocks.context.Context
import zio.blocks.docs.Doc
import zio.blocks.endpoint.{AuthType, CodecKind, Endpoint, HttpCodec, RoutePattern}
import zio.blocks.schema.Schema
import zio.blocks.scope.Scope
import zio.http.{Body, Halt, Headers, Method, Path, Request, Response, Status, URL, Version}
import zio.http.endpoint.*

/**
 * Proves [[zio.http.endpoint.Unused]] and the `.unused` extension are usable
 * from outside the `zio.http.endpoint` package with a plain wildcard import,
 * including schema derivation for an input case class.
 */
object UnusedExternalUsageSpec extends ZIOSpecDefault {

  private final case class ExternalInput(id: Int, debug: Unused[Boolean] = false.unused) derives Schema

  private val endpoint: Endpoint[Unit, ExternalInput, Int, String, AuthType.None.type] = {
    val pattern = RoutePattern(Method.POST, Path.root / "external-unused")
    Endpoint(
      pattern,
      HttpCodec.Body[CodecKind.Request, ExternalInput](Schema[ExternalInput]),
      HttpCodec.Body[CodecKind.Response, Int](Schema[Int]),
      HttpCodec.Body[CodecKind.Response, String](Schema[String]),
      AuthType.None,
      Doc.empty,
    )
  }

  private val route = endpoint.implement { (id: Int) => s"id=$id" }

  private def request(input: ExternalInput): Request =
    Request(
      method = Method.POST,
      url = URL.fromPath(Path.root / "external-unused"),
      headers = Headers.empty,
      body = Body.fromArray(Schema[ExternalInput].jsonCodec.encode(input)),
      version = Version.`HTTP/1.1`,
    )

  private def dispatch(req: Request): Response = {
    val vars = route.pattern.decode(req.method, req.url.path) match {
      case Right(v)    => v
      case Left(error) => throw new RuntimeException(s"Route pattern did not match: $error")
    }
    route.handler.handle(req, Context.empty, vars, Scope.global) match {
      case response: Response => response
      case Halt(response)     => response
    }
  }

  def spec = suite("UnusedExternalUsage")(
    test("Unused and .unused work from com.example and schema derivation round-trips the wrapped value") {
      val marked: Unused[Boolean] = true.unused
      val decoded                 = Schema[ExternalInput].jsonCodec.decode(
        Schema[ExternalInput].jsonCodec.encode(ExternalInput(7, marked)),
      )
      val response                = dispatch(request(ExternalInput(id = 7, debug = Unused(true))))
      assertTrue(
        marked.value,
        decoded.exists(input => input.id == 7 && input.debug.value),
        response.status == Status.Ok,
        Schema[String].jsonCodec.decode(response.body.toArray) == Right("id=7"),
      )
    },
  )
}
