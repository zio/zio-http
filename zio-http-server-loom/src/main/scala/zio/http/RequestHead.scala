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

package zio.http

import zio.http.h1.BodyPolicy

/**
 * Everything routing needs before the request body: method, resolved URL,
 * headers and version. Engines that can decide from the head (HTTP/1.1) route
 * without materialising or buffering the body; [[EngineDispatch]] keeps
 * `dispatch(Request)` as the eager adapter for engines that cannot (HTTP/2).
 */
private[http] final case class RequestHead(
  method: Method,
  url: URL,
  headers: Headers,
  version: Version,
)

/**
 * The routing outcome computed from a [[RequestHead]], before the body.
 *
 * `Serve` invokes the pre-matched route; `Reject` returns a response without
 * running a handler (the body is still drained according to its policy so
 * keep-alive framing stays exact).
 */
private[http] sealed trait HeadDecision[Ctx]

private[http] object HeadDecision {
  final case class Serve[Ctx](route: Route[Ctx], vars: Any, policy: BodyPolicy)        extends HeadDecision[Ctx]
  final case class Reject[Ctx](response: Response, policy: BodyPolicy, close: Boolean) extends HeadDecision[Ctx]
}
