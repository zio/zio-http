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

/**
 * Single source of truth for request-body limits and the header-based prefetch
 * decision shared by the HTTP/1.1 and HTTP/2 transports.
 */
private[http] object BodyDeliveryPolicy {

  /** `min(connector cap, route cap)`; a route can only narrow the connector. */
  def effectiveLimit(connector: Connector, routeLimit: Option[Long]): Long =
    math.min(connector.maxRequestBodySize, routeLimit.getOrElse(Long.MaxValue))

  /**
   * Prefetch only for a served request whose head declares a positive fixed
   * body length no larger than both the prefetch threshold and the effective
   * limit. A zero threshold disables prefetch for all bodies.
   */
  def shouldPrefetch(
    connector: Connector,
    bodyLimit: Long,
    routeMatched: Boolean,
    hasBody: Boolean,
    declaredLength: Long,
  ): Boolean =
    routeMatched && hasBody &&
      connector.prefetchThresholdBytes > 0L &&
      declaredLength > 0L &&
      declaredLength <= math.min(connector.prefetchThresholdBytes, bodyLimit)
}
