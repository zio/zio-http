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

package zio.http.zio

import zio._
import zio.blocks.context.Context
import zio.http._

/**
 * ZIO layer and service accessor glue for the synchronous testkit.
 *
 * Import `zio.http.zio.*` to obtain `TestServer.layer`, `TestClient.layer`,
 * `LiveTestServer.layer`, and the companion accessors that mutate/read services
 * through `ZIO.serviceWith`.
 */
implicit final class TestServerZioOps(private val companion: TestServer.type) {

  /** A fresh [[TestServer]] service per layer materialization. */
  def layer: ULayer[TestServer] =
    ZLayer.succeed(TestServer.make())

  /** Registers `route` on the provided [[TestServer]] service. */
  def addRoute(route: Route[Any]): ZIO[TestServer, Nothing, Unit] =
    ZIO.serviceWith[TestServer](_.addRoute(route))

  /** Registers `routes` on the provided [[TestServer]] service. */
  def addRoutes(routes: Routes[Any]): ZIO[TestServer, Nothing, Unit] =
    ZIO.serviceWith[TestServer](_.addRoutes(routes))

  /** Reads the provided [[TestServer]]'s in-memory [[Client]]. */
  def client: ZIO[TestServer, Nothing, Client] =
    ZIO.serviceWith[TestServer](_.client)

  /** Sends `request` to the provided [[TestServer]]'s in-memory client. */
  def send(request: Request): ZIO[TestServer, Nothing, Response] =
    ZIO.serviceWith[TestServer](_.client.send(request))
}

/** ZIO layer and accessors for the in-memory [[TestClient]] service. */
implicit final class TestClientZioOps(private val companion: TestClient.type) {

  /** A fresh [[TestClient]] service per layer materialization. */
  def layer: ULayer[TestClient] =
    ZLayer.succeed(TestClient.make())

  /** Registers `route` on the provided [[TestClient]] service. */
  def addRoute(route: Route[Any]): ZIO[TestClient, Nothing, Unit] =
    ZIO.serviceWith[TestClient](_.addRoute(route))

  /** Registers `routes` on the provided [[TestClient]] service. */
  def addRoutes(routes: Routes[Any]): ZIO[TestClient, Nothing, Unit] =
    ZIO.serviceWith[TestClient](_.addRoutes(routes))

  /** Registers an exact request/response pair on the [[TestClient]] service. */
  def addRequestResponse(expectedRequest: Request, response: Response): ZIO[TestClient, Nothing, Unit] =
    ZIO.serviceWith[TestClient](_.addRequestResponse(expectedRequest, response))

  /** Sets the fallback handler on the [[TestClient]] service. */
  def setFallbackHandler(fallback: Request => Response): ZIO[TestClient, Nothing, Unit] =
    ZIO.serviceWith[TestClient](_.setFallbackHandler(fallback))

  /** Alias for [[setFallbackHandler]] in accessor position. */
  def withFallbackHandler(fallback: Request => Response): ZIO[TestClient, Nothing, Unit] =
    ZIO.serviceWith[TestClient](_.setFallbackHandler(fallback))

  /** Sends `request` through the [[TestClient]] service. */
  def send(request: Request): ZIO[TestClient, Nothing, Response] =
    ZIO.serviceWith[TestClient](_.send(request))
}

/** ZIO scoped layers for the real loopback [[LiveTestServer]]. */
implicit final class LiveTestServerZioOps(private val companion: LiveTestServer.type) {

  /**
   * Scoped layer that starts a loopback H2C server and shuts it down on
   * release.
   */
  def layer[Ctx](routes: Routes[Ctx], context: Context[Ctx]): ZLayer[Any, Throwable, LiveTestServer] =
    ZLayer.scoped(
      ZIO.acquireRelease(
        ZIO.attempt(LiveTestServer.serve(routes, context)),
      )(server => ZIO.succeed(server.shutdown())),
    )

  /**
   * Scoped layer that starts a loopback server with `protocol` and shuts it
   * down on release.
   */
  def layer[Ctx](
    protocol: Protocol,
    routes: Routes[Ctx],
    context: Context[Ctx],
  ): ZLayer[Any, Throwable, LiveTestServer] =
    ZLayer.scoped(
      ZIO.acquireRelease(
        ZIO.attempt(LiveTestServer.serve(protocol, routes, context)),
      )(server => ZIO.succeed(server.shutdown())),
    )
}
