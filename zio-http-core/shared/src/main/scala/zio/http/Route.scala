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

import zio.blocks.endpoint.RoutePattern

final class Route[-Ctx] private (
  val pattern: RoutePattern[Any],
  val handler: Handler[Ctx, Any],
  private[http] val bodyMode: Route.BodyMode,
  private[http] val bodyLimit: Option[Long],
) {

  /**
   * Opts this route into a live request body: the engine routes from the
   * request head and hands the handler a body that is pulled as the peer's DATA
   * arrives, instead of materialising the whole body first.
   *
   * The handler contract is unchanged (`Handler.handle` still receives a
   * `Request`); only `Request.body` becomes lazy and one-shot, and its `length`
   * is unknown. Both HTTP/1.1 and HTTP/2 honour the opt-in.
   *
   * Defaults to [[Route.BodyMode.Buffer]] when not called, and the body limit
   * stays the connector's `maxRequestBodySize`.
   */
  def streamBody: Route[Ctx] = new Route(pattern, handler, Route.BodyMode.Stream, bodyLimit)

  /**
   * Opts this route into streaming with a route-level body limit of `maxBytes`,
   * which may be smaller (never larger) than the connector's
   * `maxRequestBodySize`.
   *
   * The limit is enforced while the body is read, exactly like the connector
   * cap: a declared `Content-Length` over it is rejected before the handler on
   * HTTP/1.1 (413) and reset before the handler on HTTP/2
   * (`RST_STREAM(FLOW_CONTROL_ERROR)`); a chunked/undeclared body is stopped at
   * the crossing byte by the body cursor. Exceeding the route limit never hands
   * the handler an over-limit chunk.
   */
  def streamBody(maxBytes: Long): Route[Ctx] = {
    require(maxBytes > 0L, "streamBody body limit must be positive")
    new Route(pattern, handler, Route.BodyMode.Stream, Some(maxBytes))
  }

  override def toString: String = s"Route(${pattern})"
}

object Route {

  /**
   * How an engine treats this route's request body.
   *
   *   - [[BodyMode.Buffer]] (default): read the framed body before dispatch, as
   *     today. Head-time limits (declared `content-length` over the cap) apply.
   *   - [[BodyMode.Stream]]: route from the head and hand the handler a live
   *     body that is pulled incrementally. The receive window bounds memory and
   *     the cap is enforced per frame while the handler reads.
   *
   * `Discard` is not a route mode: the engine chooses it for rejected heads.
   */
  sealed trait BodyMode
  object BodyMode {
    case object Buffer extends BodyMode
    case object Stream extends BodyMode
  }

  def apply[Ctx, V](p: RoutePattern[V], h: Handler[Ctx, V]): Route[Ctx] =
    // SAFETY: `V` is only used to connect the compile-time route pattern
    // extraction type with the compile-time handler input type. Once a Route is
    // constructed we intentionally erase `V` because Routes stores
    // heterogeneously-typed handlers together. The value extracted by
    // `RoutePattern[V]` is only ever fed back into the corresponding
    // `Handler[Ctx, V]` through this constructor boundary.
    new Route(
      p.asInstanceOf[RoutePattern[Any]],
      h.asInstanceOf[Handler[Ctx, Any]],
      BodyMode.Buffer,
      None,
    )
}
