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

import zio.blocks.chunk.Chunk

final class Routes[-Ctx] private (private[http] val routes: Chunk[Route[Ctx]]) {
  def ++[LowerCtx <: Ctx](that: Routes[LowerCtx]): Routes[LowerCtx] =
    new Routes(routes ++ that.routes)

  def @@[LowerCtx <: Ctx, UpperCtx](middleware: Middleware[UpperCtx, LowerCtx]): Routes[UpperCtx] =
    middleware(this)

  /**
   * Transforms every route's handler while preserving route metadata such as
   * [[Route#bodyLimit]]. Middleware that wraps handlers should use this method
   * (or [[Route#withHandler]]) instead of rebuilding routes with
   * `Route(route.pattern, wrapped)`.
   */
  def mapHandlers[Ctx2](f: Handler[Ctx, Any] => Handler[Ctx2, Any]): Routes[Ctx2] =
    new Routes(routes.map(route => route.withHandler(f(route.handler))))

  /**
   * Context-neutral composition: applies a middleware that neither consumes nor
   * alters the context (it only wraps handlers / passes `ctx` through), keeping
   * this Routes' type parameters unchanged.
   *
   * A separate operator from `@@` because JVM erasure forbids overloading `@@`
   * with `Middleware[Any, Any]` in shared sources.
   *
   * Note: prefer the typed `@@` when the middleware reads or provides context.
   */
  def @@@(middleware: Middleware[Any, Any]): Routes[Ctx] =
    middleware(this.asInstanceOf[Routes[Any]]).asInstanceOf[Routes[Ctx]]

  def size: Int = routes.length

  override def toString: String = s"Routes(${routes.length} routes)"
}

object Routes {
  def apply[Ctx](route: Route[Ctx], routes: Route[Ctx]*): Routes[Ctx] =
    new Routes(Chunk.fromIterable(route +: routes))

  def empty[Ctx]: Routes[Ctx] =
    new Routes(Chunk.empty)

  def fromIterable[Ctx](routes: Iterable[Route[Ctx]]): Routes[Ctx] =
    new Routes(Chunk.fromIterable(routes))
}
