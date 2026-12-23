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
package zio.http.testkit

import zio.blocks.context.Context
import zio.blocks.scope.Scope
import zio.http.{Client, Halt, Request, Response, Route}

/**
 * Minimal in-process dispatcher for exercising a [[Route]]'s real
 * [[zio.http.Handler]] without any TCP socket.
 *
 * Dispatch goes through `route.handler`, so the route's genuine request/body
 * decode and response/body encode path runs, not a shortcut that calls the user
 * handler directly.
 */
object InProcessDispatcher {

  /**
   * Dispatches `request` through `route` with an empty context, resolving a
   * `Halt` to its wrapped [[Response]].
   */
  def dispatch(route: Route[Any], request: Request): Response =
    dispatchWith(route, request, Context.empty)

  /** Dispatches `request` through `route` with `context`. */
  def dispatchWith[Ctx](route: Route[Ctx], request: Request, context: Context[Ctx]): Response = {
    val vars = route.pattern.decode(request.method, request.url.path) match {
      case Right(v)    => v
      case Left(error) => throw new RuntimeException(s"Route pattern did not match request $request: $error")
    }
    route.handler.handle(request, context, vars, Scope.global) match {
      case response: Response => response
      case Halt(response)     => response
    }
  }

  /** Dispatches `request` through `route` with `context` under `scope`. */
  def dispatchWith[Ctx](
    route: Route[Ctx],
    request: Request,
    context: Context[Ctx],
    scope: Scope,
  ): Response = {
    val vars = route.pattern.decode(request.method, request.url.path) match {
      case Right(v)    => v
      case Left(error) => throw new RuntimeException(s"Route pattern did not match request $request: $error")
    }
    route.handler.handle(request, context, vars, scope) match {
      case response: Response => response
      case Halt(response)     => response
    }
  }

  /**
   * Wraps `route` as a [[Client]] that dispatches in-process, for exercising
   * `.call`.
   */
  def clientFor(route: Route[Any]): Client =
    new Client {
      def send(request: Request): Response = dispatch(route, request)
    }
}
