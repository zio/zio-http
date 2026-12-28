/*
 * Copyright 2023 the ZIO HTTP contributors.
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

import java.io.{File, FileNotFoundException}
import java.nio.charset.Charset

import scala.annotation.nowarn

import zio._
import zio.metrics._

import zio.http.codec.{PathCodec, SegmentCodec}

/**
 * A `Middleware` transforms a whole [[Routes]] value: it can wrap every
 * handler, and it can add routes of its own (the CORS middleware adds an
 * `OPTIONS` route; the static file middlewares add a `GET` route). Apply it
 * with `routes @@ middleware`. A `HandlerAspect` is the narrower tool that only
 * wraps handlers; the companion object also has all the `HandlerAspect`
 * constructors.
 *
 * `UpperEnv` is the largest environment the middleware works with: it applies
 * to any routes whose environment is a subtype of it.
 *
 * {{{
 * import zio._
 * val routes = Routes(Method.GET / "orders" -> handler(Response.text("[]")))
 *
 * val guarded: Routes[Any, Response] =
 *   routes @@ (Middleware.timeout(5.seconds) ++ Middleware.ensureHeader("x-request-id")("generated"))
 * }}}
 *
 * @see
 *   [[https://zio.dev/zio-http/reference/aop/middleware/ Middleware]]
 */
@nowarn("msg=shadows type")
trait Middleware[-UpperEnv] { self =>

  /** Applies this middleware to `routes`. */
  def apply[Env1 <: UpperEnv, Err](routes: Routes[Env1, Err]): Routes[Env1, Err]

  /** The same as `++`. */
  def @@[UpperEnv1 <: UpperEnv](
    that: Middleware[UpperEnv1],
  ): Middleware[UpperEnv1] =
    self ++ that

  /**
   * Combines two middlewares: `that` is applied to the routes first and `self`
   * to the result, so on a request `self` runs before `that`.
   */
  def ++[UpperEnv1 <: UpperEnv](
    that: Middleware[UpperEnv1],
  ): Middleware[UpperEnv1] =
    new Middleware[UpperEnv1] {
      def apply[Env1 <: UpperEnv1, Err](
        routes: Routes[Env1, Err],
      ): Routes[Env1, Err] =
        self(that(routes))
    }
}

/**
 * Built-in middlewares: CORS, metrics, tracing, log annotations, timeouts,
 * header forwarding, and serving static files. It also has every
 * `HandlerAspect` constructor, such as `Middleware.basicAuth` or
 * `Middleware.requestLogging`.
 */
@nowarn("msg=shadows type")
object Middleware extends HandlerAspects {

  final protected override def addHeader(name: CharSequence, value: CharSequence): HandlerAspect[Any, Unit] =
    HandlerAspect.addHeader[String](name.toString, value.toString)

  /**
   * Configuration for the CORS aspect.
   */
  final case class CorsConfig(
    allowedOrigin: Header.Origin => Option[Header.AccessControlAllowOrigin] = origin =>
      Some(Header.AccessControlAllowOrigin.Specific(origin)),
    allowedMethods: Header.AccessControlAllowMethods = Header.AccessControlAllowMethods.All,
    allowedHeaders: Header.AccessControlAllowHeaders = Header.AccessControlAllowHeaders.All,
    allowCredentials: Header.AccessControlAllowCredentials = Header.AccessControlAllowCredentials.Allow,
    exposedHeaders: Header.AccessControlExposeHeaders = Header.AccessControlExposeHeaders.All,
    maxAge: Option[Header.AccessControlMaxAge] = None,
  )

  /**
   * Creates a aspect for Cross-Origin Resource Sharing (CORS) using default
   * options, the defaults of [[CorsConfig]].
   * @see
   *   https://developer.mozilla.org/en-US/docs/Web/HTTP/CORS
   */
  def cors: Middleware[Any] = cors(CorsConfig())

  /**
   * Creates a aspect for Cross-Origin Resource Sharing (CORS).
   *
   * It adds an `OPTIONS` route for every path that answers preflight requests:
   * 204 No Content with the CORS headers when the request has an `Origin` that
   * `config.allowedOrigin` accepts and an `Access-Control-Request-Method` in
   * `config.allowedMethods`, and 404 Not Found otherwise. Other requests that
   * carry an `Origin` get the CORS headers added to their response when the
   * origin is accepted, and a 403 Forbidden response when it is not. Requests
   * without an `Origin` header pass through unchanged.
   *
   * @see
   *   https://developer.mozilla.org/en-US/docs/Web/HTTP/CORS
   */
  def cors(config: CorsConfig): Middleware[Any] = {
    // Pre-build the allowed headers Set once at construction time to avoid per-request allocation
    val allowedHeadersSet: Set[String] =
      config.allowedHeaders match {
        case s: Header.AccessControlAllowHeaders.Some => s.values.toSet
        case _                                        => Set.empty
      }

    // Pre-build fixed headers at construction time to avoid per-request allocation.
    // The repetition of config fields across branches is intentional: each call to
    // Headers(...) produces a flat FromIterable, avoiding any Concat wrapper that
    // Headers#++ would introduce.
    val (nonPreflightHeaders, preflightBaseHeaders) =
      config.maxAge match {
        case Some(maxAge) =>
          (
            Headers(config.allowedMethods, config.allowCredentials, config.exposedHeaders, maxAge),
            Headers(config.allowedMethods, config.allowCredentials, maxAge),
          )
        case None         =>
          (
            Headers(config.allowedMethods, config.allowCredentials, config.exposedHeaders),
            Headers(config.allowedMethods, config.allowCredentials),
          )
      }

    def allowedHeaders(
      requestedHeaders: Option[Header.AccessControlRequestHeaders],
      allowedHeaders: Header.AccessControlAllowHeaders,
    ): Header.AccessControlAllowHeaders =
      // Returning an intersection of requested headers and allowed headers
      // if there are no requested headers, we return the configured allowed headers without modification
      allowedHeaders match {
        case _: Header.AccessControlAllowHeaders.Some =>
          requestedHeaders match {
            case Some(Header.AccessControlRequestHeaders(headers)) =>
              val intersection = headers.toSet.intersect(allowedHeadersSet)
              NonEmptyChunk.fromIterableOption(intersection) match {
                case Some(values) => Header.AccessControlAllowHeaders.Some(values)
                case None         => Header.AccessControlAllowHeaders.None
              }
            case None                                              => allowedHeaders
          }
        case Header.AccessControlAllowHeaders.All     =>
          requestedHeaders match {
            case Some(Header.AccessControlRequestHeaders(headers)) => Header.AccessControlAllowHeaders.Some(headers)
            case _                                                 => Header.AccessControlAllowHeaders.All
          }
        case Header.AccessControlAllowHeaders.None    => Header.AccessControlAllowHeaders.None
      }

    def corsHeaders(
      allowOrigin: Header.AccessControlAllowOrigin,
      requestedHeaders: Option[Header.AccessControlRequestHeaders],
      isPreflight: Boolean,
    ): Headers =
      if (isPreflight)
        Headers(allowOrigin, allowedHeaders(requestedHeaders, config.allowedHeaders)) ++ preflightBaseHeaders
      else
        Headers(allowOrigin) ++ nonPreflightHeaders

    // HandlerAspect:
    val aspect =
      HandlerAspect.interceptHandlerStateful[Any, Headers, Unit](
        Handler.fromFunctionZIO[Request] { request =>
          val originHeader = request.header(Header.Origin)
          val acrhHeader   = request.header(Header.AccessControlRequestHeaders)

          originHeader match {
            case Some(origin) =>
              config.allowedOrigin(origin) match {
                case Some(allowOrigin) =>
                  ZIO.succeed((corsHeaders(allowOrigin, acrhHeader, isPreflight = false), (request, ())))
                case _                 =>
                  // Origin is not allowed - reject the request with 403 Forbidden
                  ZIO.fail(Response.status(Status.Forbidden))
              }

            case None => ZIO.succeed((Headers.empty, (request, ())))
          }
        },
      )(Handler.fromFunction[(Headers, Response)] { case (headers, response) =>
        response.addHeaders(headers)
      })

    val optionsRoute = {
      implicit val trace: Trace = Trace.empty

      Method.OPTIONS / trailing -> handler { (_: Path, request: Request) =>
        val originHeader = request.header(Header.Origin)
        val acrmHeader   = request.header(Header.AccessControlRequestMethod)
        val acrhHeader   = request.header(Header.AccessControlRequestHeaders)

        (
          originHeader,
          acrmHeader,
        ) match {
          case (Some(origin), Some(acrm)) =>
            config.allowedOrigin(origin) match {
              case Some(allowOrigin) if config.allowedMethods.contains(acrm.method) =>
                Response(
                  Status.NoContent,
                  headers = corsHeaders(allowOrigin, acrhHeader, isPreflight = true),
                )

              case _ =>
                Response.notFound
            }
          case _                          =>
            Response.notFound
        }
      }
    }

    new Middleware[Any] {
      def apply[Env1, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        optionsRoute +: (routes @@ aspect)
    }
  }

  /**
   * Adds a header of type `header`, with the value from `make`, to every
   * request that has no header with that name. `make` is evaluated for each
   * such request.
   */
  def ensureHeader(header: Header.HeaderType)(make: => header.HeaderValue): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1] {
            handler { (req: Request) =>
              if (req.headers.contains(header.name)) h(req)
              else h(req.addHeader(make))
            }
          }
        }
    }

  /**
   * Adds the header `headerName`, with the value from `make`, to every request
   * that has no header with that name. `make` is evaluated for each such
   * request.
   *
   * {{{
   * val routes = Routes(Method.GET / "items" -> handler((req: Request) => Response.text(req.headers.get("x-trace-id").getOrElse("none"))))
   *
   * val traced = routes @@ Middleware.ensureHeader("x-trace-id")("t-0001")
   * // a request without x-trace-id gets the body "t-0001"
   * }}}
   */
  def ensureHeader(headerName: String)(make: => String): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1] {
            handler { (req: Request) =>
              if (req.headers.contains(headerName)) h(req)
              else h(req.addHeader[String](headerName, make))
            }
          }
        }
    }

  private[http] case class ForwardedHeaders(headers: Headers)

  /**
   * Stores the headers that `f` picks from each request in the request's
   * `RequestStore`, so that a [[ZClient]] with `ZClientAspect.forwardHeaders`
   * adds them to the requests it sends while that request is handled.
   */
  def forwardHeaders(f: Headers => Headers)(implicit trace: Trace): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1] {
            handler { (req: Request) =>
              val headerValues = f(req.headers)
              RequestStore.update[ForwardedHeaders] { old =>
                ForwardedHeaders {
                  old.map(_.headers).getOrElse(Headers.empty) ++
                    Headers.fromIterable(headerValues)
                }
              } *> h(req)
            }
          }
        }
    }

  /**
   * Stores the request's headers of the given types in the request's
   * `RequestStore`, so that a [[ZClient]] with `ZClientAspect.forwardHeaders`
   * adds them to the requests it sends while that request is handled. Headers
   * the request does not have are skipped.
   */
  def forwardHeaders(header: Header.HeaderType, headers: Header.HeaderType*)(implicit
    trace: Trace,
  ): Middleware[Any] = {
    val allHeaders = header +: headers
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1] {
            handler { (req: Request) =>
              val headerValues = ChunkBuilder.make[Header]()
              headerValues.sizeHint(allHeaders.length)
              var i            = 0
              while (i < allHeaders.length) {
                val name = allHeaders(i)
                req.headers.get(name).foreach { value =>
                  headerValues += value
                }
                i += 1
              }
              RequestStore.update[ForwardedHeaders] { old =>
                ForwardedHeaders {
                  old.map(_.headers).getOrElse(Headers.empty) ++
                    Headers.fromIterable(headerValues.result())
                }
              } *> h(req)
            }
          }
        }
    }
  }

  /**
   * Stores the request's headers with the given names in the request's
   * `RequestStore`, so that a [[ZClient]] with `ZClientAspect.forwardHeaders`
   * adds them to the requests it sends while that request is handled. Headers
   * the request does not have are skipped.
   */
  def forwardHeaders(headerName: String, headerNames: String*)(implicit trace: Trace): Middleware[Any] = {
    val allHeaders = headerName +: headerNames
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1] {
            handler { (req: Request) =>
              val headerValues = ChunkBuilder.make[Header]()
              headerValues.sizeHint(allHeaders.length)
              var i            = 0
              while (i < allHeaders.length) {
                val name = allHeaders(i)
                req.headers.get(name).foreach { value =>
                  headerValues += Header.Custom(name, value)
                }
                i += 1
              }
              RequestStore.update[ForwardedHeaders] { old =>
                ForwardedHeaders {
                  old.map(_.headers).getOrElse(Headers.empty) ++
                    Headers.fromIterable(headerValues.result())
                }
              } *> h(req)
            }
          }
        }
    }
  }

  /**
   * Creates a middleware that annotates the log messages logged while a request
   * is handled with the annotation `key` = `value`.
   */
  def logAnnotate(key: => String, value: => String)(implicit trace: Trace): Middleware[Any] =
    logAnnotate(LogAnnotation(key, value))

  /**
   * Creates a middleware that annotates the log messages logged while a request
   * is handled with the given annotations.
   */
  def logAnnotate(logAnnotation: => LogAnnotation, logAnnotations: LogAnnotation*)(implicit
    trace: Trace,
  ): Middleware[Any] =
    logAnnotate((logAnnotation +: logAnnotations).toSet)

  /**
   * Creates a middleware that annotates the log messages logged while a request
   * is handled with the given annotations. `logAnnotations` is evaluated for
   * each request.
   */
  def logAnnotate(logAnnotations: => Set[LogAnnotation])(implicit trace: Trace): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1](handler((req: Request) => ZIO.logAnnotate(logAnnotations)(h(req))))

        }
    }

  /**
   * Creates a middleware that runs `logAnnotations` for each request and
   * annotates the log messages logged while the request is handled with the
   * result.
   */
  def logAnnotateZIO[Env](
    logAnnotations: => URIO[Env, Set[LogAnnotation]],
  )(implicit trace: Trace): Middleware[Env] =
    new Middleware[Env] {
      def apply[Env1 <: Env, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1](handler((req: Request) => logAnnotations.flatMap(ZIO.logAnnotate(_)(h(req)))))
        }
    }

  /**
   * Creates a middleware that will annotate log messages that are logged while
   * a request is handled with log annotations derived from the request.
   */
  def logAnnotate(fromRequest: Request => Set[LogAnnotation])(implicit trace: Trace): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { h =>
          Handler.scoped[Env1](handler((req: Request) => ZIO.logAnnotate(fromRequest(req))(h(req))))
        }
    }

  /**
   * Creates a middleware that will annotate log messages that are logged while
   * a request is handled with the names and the values of the specified
   * headers. A header the request does not have is annotated with an empty
   * value.
   */
  def logAnnotateHeaders(headerName: String, headerNames: String*)(implicit trace: Trace): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] = {
        val headers = headerName +: headerNames
        routes.transform[Env1] { h =>
          Handler.scoped[Env1] {
            handler((req: Request) => {
              val annotations = Set.newBuilder[LogAnnotation]
              annotations.sizeHint(headers.length)
              var i           = 0
              while (i < headers.length) {
                val name = headers(i)
                annotations += LogAnnotation(name, req.headers.get(name).mkString)
                i += 1
              }
              ZIO.logAnnotate(annotations.result())(h(req))
            })
          }
        }
      }
    }

  /**
   * Creates middleware that will annotate log messages that are logged while a
   * request is handled with the names and the values of the specified headers.
   */
  def logAnnotateHeaders(header: Header.HeaderType, headers: Header.HeaderType*)(implicit
    trace: Trace,
  ): Middleware[Any] =
    logAnnotateHeaders(header.name, headers.map(_.name): _*)

  /**
   * Creates a middleware that answers a request with an empty 408 Request
   * Timeout response when its handler does not finish within `duration`. The
   * handler is interrupted.
   */
  def timeout(duration: Duration)(implicit trace: Trace): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        routes.transform[Env1] { handler =>
          handler.timeoutFail(Response(status = Status.RequestTimeout))(duration)
        }
    }

  /**
   * Creates middleware that will track metrics.
   *
   * Each metric is tagged with `method`, `path` (the route pattern, such as
   * `/user/{id}`) and the `extraLabels`; the request counter and the duration
   * histogram are also tagged with the response `status`. Handler failures and
   * defects are counted with the status of the response they turn into.
   *
   * @param concurrentRequestsName
   *   Concurrent HTTP requests metric name, a gauge.
   * @param totalRequestsName
   *   Total HTTP requests metric name.
   * @param requestDurationName
   *   HTTP request duration metric name.
   * @param requestDurationBoundaries
   *   Boundaries for the HTTP request duration metric.
   * @param extraLabels
   *   A set of extra labels all metrics will be tagged with.
   */
  def metrics(
    concurrentRequestsName: String = "http_concurrent_requests_total",
    totalRequestsName: String = "http_requests_total",
    requestDurationName: String = "http_request_duration_seconds",
    requestDurationBoundaries: MetricKeyType.Histogram.Boundaries = defaultBoundaries,
    extraLabels: Set[MetricLabel] = Set.empty,
  )(implicit trace: Trace): Middleware[Any] = {
    val requestsTotal: Metric.Counter[RuntimeFlags] = Metric.counterInt(totalRequestsName)
    val concurrentRequests: Metric.Gauge[Double]    = Metric.gauge(concurrentRequestsName)
    val requestDuration: Metric.Histogram[Double]   = Metric.histogram(requestDurationName, requestDurationBoundaries)
    val nanosToSeconds: Double                      = 1e9d

    def labelsForRequest(routePattern: RoutePattern[_]): Set[MetricLabel] =
      Set(
        MetricLabel("method", routePattern.method.render),
        MetricLabel("path", routePattern.pathCodec.render),
      ) ++ extraLabels

    def labelsForResponse(res: Response): Set[MetricLabel] =
      Set(
        MetricLabel("status", res.status.code.toString),
      )

    def report(
      start: Long,
      requestLabels: Set[MetricLabel],
      labels: Set[MetricLabel],
    )(implicit trace: Trace): ZIO[Any, Nothing, Unit] =
      for {
        _   <- requestsTotal.tagged(labels).increment
        _   <- concurrentRequests.tagged(requestLabels).decrement
        end <- ZIO.succeed(java.lang.System.nanoTime())
        took = end - start
        _ <- requestDuration.tagged(labels).update(took / nanosToSeconds)
      } yield ()

    def aspect(routePattern: RoutePattern[_])(implicit trace: Trace): HandlerAspect[Any, Unit] = {
      // Computed once at route registration time, not per request
      val requestLabels = labelsForRequest(routePattern)

      HandlerAspect.interceptHandlerStateful(Handler.fromFunctionZIO[Request] { req =>
        for {
          start <- ZIO.succeed(java.lang.System.nanoTime())
          _     <- concurrentRequests.tagged(requestLabels).increment
        } yield ((start, requestLabels), (req, ()))
      })(Handler.fromFunctionZIO[((Long, Set[MetricLabel]), Response)] { case ((start, requestLabels), response) =>
        val allLabels = requestLabels ++ labelsForResponse(response)

        report(start, requestLabels, allLabels).as(response)
      })
    }

    new Middleware[Any] {
      def apply[Env1, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        Routes.fromIterable(
          routes.routes.map(route => route.transform[Env1](handler => handler.sandbox @@ aspect(route.routePattern))),
        )
    }
  }

  /**
   * Creates middleware that will track metrics, with additional labels derived
   * from the response.
   *
   * @param responseLabels
   *   A pure function that derives additional metric labels from the response
   *   (e.g. status class, specific headers). Invoked once per response.
   * @param pathLabelMapper
   *   Maps the rendered route pattern (such as `/user/{id}`) to the value of
   *   the `path` label.
   * @param concurrentRequestsName
   *   Concurrent HTTP requests metric name.
   * @param totalRequestsName
   *   Total HTTP requests metric name.
   * @param requestDurationName
   *   HTTP request duration metric name.
   * @param requestDurationBoundaries
   *   Boundaries for the HTTP request duration metric.
   * @param extraLabels
   *   A set of extra labels all metrics will be tagged with.
   */
  def metrics(
    responseLabels: Response => Set[MetricLabel],
    pathLabelMapper: String => String,
    concurrentRequestsName: String,
    totalRequestsName: String,
    requestDurationName: String,
    requestDurationBoundaries: MetricKeyType.Histogram.Boundaries,
    extraLabels: Set[MetricLabel],
  )(implicit trace: Trace): Middleware[Any] = {
    val requestsTotal: Metric.Counter[RuntimeFlags] = Metric.counterInt(totalRequestsName)
    val concurrentRequests: Metric.Gauge[Double]    = Metric.gauge(concurrentRequestsName)
    val requestDuration: Metric.Histogram[Double]   = Metric.histogram(requestDurationName, requestDurationBoundaries)
    val nanosToSeconds: Double                      = 1e9d

    def labelsForRequest(routePattern: RoutePattern[_]): Set[MetricLabel] =
      Set(
        MetricLabel("method", routePattern.method.render),
        MetricLabel("path", pathLabelMapper(routePattern.pathCodec.render)),
      ) ++ extraLabels

    def labelsForResponse(res: Response): Set[MetricLabel] =
      Set(
        MetricLabel("status", res.status.code.toString),
      ) ++ responseLabels(res)

    def report(
      start: Long,
      requestLabels: Set[MetricLabel],
      labels: Set[MetricLabel],
    )(implicit trace: Trace): ZIO[Any, Nothing, Unit] =
      for {
        _   <- requestsTotal.tagged(labels).increment
        _   <- concurrentRequests.tagged(requestLabels).decrement
        end <- ZIO.succeed(java.lang.System.nanoTime())
        took = end - start
        _ <- requestDuration.tagged(labels).update(took / nanosToSeconds)
      } yield ()

    def aspect(routePattern: RoutePattern[_])(implicit trace: Trace): HandlerAspect[Any, Unit] = {
      val requestLabels = labelsForRequest(routePattern)

      HandlerAspect.interceptHandlerStateful(Handler.fromFunctionZIO[Request] { req =>
        for {
          start <- ZIO.succeed(java.lang.System.nanoTime())
          _     <- concurrentRequests.tagged(requestLabels).increment
        } yield ((start, requestLabels), (req, ()))
      })(Handler.fromFunctionZIO[((Long, Set[MetricLabel]), Response)] { case ((start, requestLabels), response) =>
        val allLabels = requestLabels ++ labelsForResponse(response)

        report(start, requestLabels, allLabels).as(response)
      })
    }

    new Middleware[Any] {
      def apply[Env1, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        Routes.fromIterable(
          routes.routes.map(route => route.transform[Env1](handler => handler.sandbox @@ aspect(route.routePattern))),
        )
    }
  }

  /**
   * Creates middleware that will track metrics, with additional labels derived
   * from the response. Uses default metric names and boundaries.
   *
   * @param responseLabels
   *   A pure function that derives additional metric labels from the response
   *   (e.g. status class, specific headers). Invoked once per response.
   * @param pathLabelMapper
   *   Maps the rendered route pattern (such as `/user/{id}`) to the value of
   *   the `path` label.
   * @param extraLabels
   *   A set of extra labels all metrics will be tagged with.
   */
  def metrics(
    responseLabels: Response => Set[MetricLabel],
    pathLabelMapper: String => String,
    extraLabels: Set[MetricLabel],
  )(implicit trace: Trace): Middleware[Any] =
    metrics(
      responseLabels = responseLabels,
      pathLabelMapper = pathLabelMapper,
      concurrentRequestsName = "http_concurrent_requests_total",
      totalRequestsName = "http_requests_total",
      requestDurationName = "http_request_duration_seconds",
      requestDurationBoundaries = defaultBoundaries,
      extraLabels = extraLabels,
    )

  /**
   * Creates middleware for HTTP request tracing using ZIO's built-in log spans
   * and annotations. Each request runs inside a log span named by `spanName`,
   * with the log annotations `http.method`, `http.route` (the route pattern)
   * and `http.target` (the path and query string), plus those from
   * `additionalAttributes`.
   *
   * @param spanName
   *   Derives the span name from the route pattern and request. Defaults to
   *   "{METHOD} {route}" per OpenTelemetry semantic conventions.
   * @param additionalAttributes
   *   Derives additional log annotations from the request.
   */
  def tracing(
    spanName: (RoutePattern[_], Request) => String = (routePattern, request) =>
      s"${request.method.render} ${routePattern.pathCodec.render}",
    additionalAttributes: Request => Set[LogAnnotation] = _ => Set.empty,
  )(implicit trace: Trace): Middleware[Any] =
    new Middleware[Any] {
      def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] =
        Routes.fromIterable(
          routes.routes.map { route =>
            val routePattern = route.routePattern
            route.transform[Env1] { h =>
              Handler.scoped[Env1](handler { (request: Request) =>
                val name        = spanName(routePattern, request)
                val annotations = Set(
                  LogAnnotation("http.method", request.method.render),
                  LogAnnotation("http.route", routePattern.pathCodec.render),
                  LogAnnotation("http.target", request.url.path.encode + request.url.queryParams.encode),
                ) ++ additionalAttributes(request)

                ZIO.logSpan(name) {
                  ZIO.logAnnotate(annotations) {
                    h(request)
                  }
                }
              })
            }
          },
        )
    }

  private sealed trait StaticServe[-R, +E] { self =>
    def run(path: Path, req: Request): Handler[R, E, Request, Response]

  }

  private object StaticServe {
    def make[R, E](f: (Path, Request) => Handler[R, E, Request, Response]): StaticServe[R, E] =
      new StaticServe[R, E] {
        override def run(path: Path, request: Request) = f(path, request)
      }

    def fromDirectory(docRoot: File)(implicit trace: Trace): StaticServe[Any, Throwable] = make { (path, _) =>
      val target = new File(docRoot.getAbsolutePath + path.encode)
      if (target.getCanonicalPath.startsWith(docRoot.getCanonicalPath))
        Handler.fromFile(target, Charset.defaultCharset())
      else {
        Handler.fromZIO(
          ZIO.logWarning(s"attempt to access file outside of docRoot: ${target.getAbsolutePath}"),
        ) *> Handler.badRequest
      }
    }

    def fromResource(resourcePrefix: String)(implicit trace: Trace): StaticServe[Any, Throwable] = make { (path, _) =>
      // validate that resourcePrefix starts with an optional slash, followed by at least 1 java identifier character
      val rp = if (resourcePrefix.startsWith("/")) resourcePrefix else "/" + resourcePrefix
      if (rp.length < 2 || !Character.isJavaIdentifierStart(rp.charAt(1))) {
        Handler.die(new IllegalArgumentException("resourcePrefix must have at least 1 valid character"))
      } else {
        Handler.fromResource(s"${resourcePrefix}/${path.dropLeadingSlash.encode}")
      }
    }

  }

  private def toMiddleware(path: Path, staticServe: StaticServe[Any, Throwable])(implicit
    trace: Trace,
  ): Middleware[Any] =
    new Middleware[Any] {

      private def checkFishy(acc: Boolean, segment: String): Boolean = {
        val stop = segment.indexOf('/') >= 0 || segment.indexOf('\\') >= 0 || segment == ".."
        acc || stop
      }

      override def apply[Env1 <: Any, Err](routes: Routes[Env1, Err]): Routes[Env1, Err] = {
        val mountpoint =
          Method.GET / path.segments.map(PathCodec.literal).reduceLeftOption(_ / _).getOrElse(PathCodec.empty)
        val pattern    = mountpoint / trailing
        val other      = Routes(
          pattern -> Handler
            .identity[Request]
            .flatMap { request =>
              val isFishy = request.path.segments.foldLeft(false)(checkFishy)
              if (isFishy) {
                Handler.fromZIO(ZIO.logWarning(s"fishy request detected: ${request.path.encode}")) *> Handler.badRequest
              } else {
                val segs   = pattern.pathCodec.segments.collect { case SegmentCodec.Literal(v) =>
                  v
                }
                val unnest = segs.foldLeft(Path.empty)(_ / _).addLeadingSlash
                val path   = request.path.unnest(unnest).addLeadingSlash
                staticServe
                  .run(path, request)
                  .catchSome { case _: FileNotFoundException => Handler.notFound }
                  .sandbox
              }
            },
        )
        routes ++ other
      }

    }

  /**
   * Creates a middleware for serving static files from the directory `docRoot`
   * at the url path `path`.
   *
   * Example: `val serveDirectory = Middleware.serveDirectory(Path.empty /
   * "assets", new File("/some/local/path"))`
   *
   * With this middleware in place, a request to
   * `https://www.domain.com/assets/folder/file1.jpg` would serve the local file
   * `/some/local/path/folder/file1.jpg`.
   *
   * It adds a `GET` route under `path`; a file that does not exist gives 404
   * Not Found.
   */
  def serveDirectory(path: Path, docRoot: File)(implicit trace: Trace): Middleware[Any] =
    toMiddleware(path, StaticServe.fromDirectory(docRoot))

  /**
   * Creates a middleware for serving static files at URL path `path` from
   * resources with the given `resourcePrefix`.
   *
   * Example: `Middleware.serveResources(Path.empty / "assets", "webapp")`
   *
   * With this middleware in place, a request to
   * `https://www.domain.com/assets/folder/file1.jpg` would serve the file
   * `src/main/resources/webapp/folder/file1.jpg`. Note how the URL path is
   * removed and the resourcePrefix prepended.
   *
   * Most build systems support resources in the `src/main/resources` directory.
   * In the above example, the file `src/main/resources/webapp/folder/file1.jpg`
   * would be served.
   *
   * * The `resourcePrefix` defaults to `"public"`. To prevent insecure sharing
   * of * resource files, `resourcePrefix` must start with a `/` followed by at
   * least 1 *
   * [[java.lang.Character.isJavaIdentifierStart(x\$1:Char)* valid java identifier character]].
   * The `/` * will be prepended if it is not present.
   */
  def serveResources(path: Path, resourcePrefix: String = "public")(implicit trace: Trace): Middleware[Any] =
    toMiddleware(path, StaticServe.fromResource(resourcePrefix))

  /**
   * Creates a middleware for managing the flash scope. When a request carries
   * the flash cookie, the response gets a `Set-Cookie` header that clears it,
   * so a flash value is shown once.
   */
  def flashScopeHandling: HandlerAspect[Any, Unit] = Middleware.intercept { (req, resp) =>
    req.cookie(Flash.COOKIE_NAME).fold(resp)(flash => resp.addCookie(Cookie.clear(flash.name)))
  }

}
