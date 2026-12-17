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
  private[http] val bodyLimitBytes: Option[Long],
) {

  /**
   * Caps the request-body size for this route at `maxBytes`, independently of
   * the connector's `maxRequestBodySize`. The effective limit is the smaller of
   * the two, so a route can narrow the cap but never raise it.
   *
   * Calling `bodyLimit` again replaces the previous route limit. `maxBytes`
   * must be positive.
   *
   * A declared `Content-Length` over the limit is rejected before the handler
   * runs (`413` and close on HTTP/1.1, `RST_STREAM(FLOW_CONTROL_ERROR)` on
   * HTTP/2); a chunked/unknown-length body is stopped at the crossing chunk
   * before any over-limit chunk is handed to the handler.
   *
   * Request bodies stream by default; there is no route-level buffered body
   * mode.
   */
  def bodyLimit(maxBytes: Long): Route[Ctx] = {
    require(maxBytes > 0L, "bodyLimit must be positive")
    new Route(pattern, handler, Some(maxBytes))
  }

  /**
   * Replaces the handler while preserving all route metadata (such as
   * [[bodyLimit]]). Middleware wrapping a route must use this method or
   * [[Routes#mapHandlers]] instead of `Route(route.pattern, wrapped)` so route
   * metadata survives the wrapper.
   */
  def withHandler[Ctx2](h: Handler[Ctx2, Any]): Route[Ctx2] =
    new Route(pattern, h, bodyLimitBytes)

  override def toString: String = s"Route(${pattern})"
}

object Route {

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
      None,
    )
}
