package zio.http.body

import scala.annotation.implicitNotFound

import zio.http.Halt
import zio.http.Handler
import zio.http.Headers
import zio.http.Method
import zio.http.Request
import zio.http.Response
import zio.http.ToHandler
import zio.http.URL
import zio.http.Version

/**
 * The static body state of a [[TypedRequest]].
 *
 *   - [[Bodyless]]: the request has no body to read; answer it directly.
 *   - [[HasBody]]: the request has a readable body; a cursor must be consumed or
 *     the body explicitly discarded before answering.
 */
sealed trait BodyState
sealed trait Bodyless extends BodyState
sealed trait HasBody  extends BodyState

@implicitNotFound(
  "TypedRequest[${S}] has no readable body. Only TypedRequest[HasBody] can be pulled or discarded: " +
    "a bodyless request has no cursor. Answer it directly with `request.respond(response)`.",
)
sealed trait CanConsume[S <: BodyState]

object CanConsume {
  implicit val hasBodyCanConsume: CanConsume[HasBody] = new CanConsume[HasBody] {}
}

@implicitNotFound(
  "Cannot respond to TypedRequest[${S}] before its body is drained or discarded. Read it to the end with " +
    "`cursor.readAll()` (or `cursor.drain()`), then `drained.respond(response)`; or refuse it with " +
    "`request.discard(response)`. Answering before the body is read would desynchronise the connection.",
)
sealed trait CanRespondDirectly[S <: BodyState]

object CanRespondDirectly {
  implicit val bodylessCanRespondDirectly: CanRespondDirectly[Bodyless] = new CanRespondDirectly[Bodyless] {}
}

@implicitNotFound(
  "TypedRequest has no eager `body` accessor. A v4 request body is pulled, one chunk at a time, so a handler " +
    "never buffers a body it does not need. Use `cursor.readAll()`, `cursor.text(limit)`, or `cursor.drain()`.",
)
sealed trait NoEagerBody

/**
 * A request view whose body state is part of the type. It is an additive API:
 * `Handler`, `Request`, `Response` and `Routes` are unchanged, and a route
 * accepts it through the existing `ToHandler` conversions
 * (`Route(pattern, handler(typed)))`).
 *
 * `TypedRequest[HasBody]` has a one-shot [[BodyCursor]]; `TypedRequest[Bodyless]`
 * can be answered directly. A body-carrying handler must produce a
 * [[BodyResult]], which requires either a [[Drained]] token (body consumed) or
 * an explicit [[TypedRequest.discard]].
 *
 * Streaming is a route decision: on a route with `.streamBody`, the engine hands
 * the typed handler the live cursor and the handler sees bytes while the peer is
 * still uploading. On a buffered route the body is already materialised, so the
 * cursor is served from that chunk (and `discard` is a no-op for the wire).
 */
final class TypedRequest[S <: BodyState] private[http] (
  val method: Method,
  val url: URL,
  val headers: Headers,
  val version: Version,
  private val bodySource: BodySource,
  private val bodyPresent: Boolean,
) {

  private var cursorValue: BodyCursor = null
  private var discarded: Boolean      = false

  /** True when this request carries a readable body. */
  def hasBody: Boolean = bodyPresent

  /** Diagnostic-only: a typed request has no eager body accessor. */
  def body(using NoEagerBody): Nothing =
    throw new IllegalStateException("TypedRequest has no eager body accessor")

  /**
   * The request body handle. One cursor per request; it is created on first
   * access and is one-shot.
   */
  def cursor(using CanConsume[S]): BodyCursor = {
    if (!bodyPresent || bodySource == null)
      throw new IllegalStateException("This request has no readable body")
    if (discarded) throw new IllegalStateException("This request body was already discarded; it cannot be read")
    if (cursorValue == null) cursorValue = new BodyCursor(bodySource)
    cursorValue
  }

  /**
   * Consumes the rest of the body and returns the token required to answer.
   */
  def drain()(using CanConsume[S]): Drained =
    cursor.drain()

  /**
   * Refuses the body without reading it. The engine keeps the connection's
   * framing correct afterwards (drain on HTTP/1.1, reset after the response on
   * HTTP/2), so this is the early-rejection verb.
   */
  def discard(response: Response)(using CanConsume[S]): BodyResult = {
    if (cursorValue != null && cursorValue.isEnded) {
      // Reading the body to its end and then "refusing" it is a contradiction:
      // answer through the drained token instead.
      throw new IllegalStateException("This request body is already drained; answer with `drained.respond`")
    }
    discarded = true
    BodyResult.Refused(response, if (cursorValue == null) 0L else cursorValue.bytesRead)
  }

  /** Answers a request that has no body to read. */
  def respond(response: Response | Halt)(using CanRespondDirectly[S]): Response | Halt =
    response
}

object TypedRequest {

  private[http] def hasBody(request: Request, source: BodySource): TypedRequest[HasBody] =
    new TypedRequest[HasBody](
      request.method,
      request.url,
      request.headers,
      request.version,
      source,
      bodyPresent = true,
    )

  private[http] def bodyless(request: Request): TypedRequest[Bodyless] =
    new TypedRequest[Bodyless](
      request.method,
      request.url,
      request.headers,
      request.version,
      BodySource.empty,
      bodyPresent = false,
    )

  /**
   * `TypedRequest[HasBody] => BodyResult` as a route handler. A body-read
   * failure surfaces here as `413` (a limit) or `400` (malformed framing),
   * never as a defect-handler `500`.
   */
  implicit def hasBodyFunctionIsHandler: ToHandler.Aux[TypedRequest[HasBody] => BodyResult, Any, Any] =
    new ToHandler[TypedRequest[HasBody] => BodyResult] {
      type Ctx  = Any
      type Vars = Any

      def toHandler(h: TypedRequest[HasBody] => BodyResult): Handler[Ctx, Vars] =
        Handler.typedBody { (request, _, _, _, source) =>
          try h(TypedRequest.hasBody(request, source)).response
          catch {
            case failure: BodyReadException => BodyReadException.toResponse(failure)
          }
        }
    }

  /**
   * `TypedRequest[Bodyless] => Response | Halt` as a route handler. A bodyless
   * handler returns the normal response shape; there is no body to drain.
   */
  implicit def bodylessFunctionIsHandler: ToHandler.Aux[TypedRequest[Bodyless] => (Response | Halt), Any, Any] =
    new ToHandler[TypedRequest[Bodyless] => (Response | Halt)] {
      type Ctx  = Any
      type Vars = Any

      def toHandler(h: TypedRequest[Bodyless] => (Response | Halt)): Handler[Ctx, Vars] =
        Handler.typedBody { (request, _, _, _, _) =>
          h(TypedRequest.bodyless(request))
        }
    }
}
