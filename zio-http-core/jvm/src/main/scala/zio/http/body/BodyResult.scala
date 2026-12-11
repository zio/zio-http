package zio.http.body

import zio.http.Halt
import zio.http.Response

/**
 * The result of a typed, body-carrying handler. It cannot be produced without a
 * terminal token: either a [[Drained]] (the body was read to the end) or a
 * [[Discarded]] (the handler refused the body). That is what makes "respond
 * before the body is drained" a compile error without changing `Handler` or
 * `Response`.
 */
sealed trait BodyResult extends Product with Serializable {

  /** The handler's answer. */
  private[http] def response: Response | Halt
}

object BodyResult {

  private[http] final case class Consumed(body: Response | Halt, bytesRead: Long) extends BodyResult {
    private[http] def response: Response | Halt = body
  }

  private[http] final case class Refused(body: Response, bytesRead: Long) extends BodyResult {
    private[http] def response: Response | Halt = body
  }
}

/**
 * Terminal token: the request body was read to its end. The only way to answer
 * a request whose body carries a `TypedRequest[HasBody]` is to get one of these
 * (or to refuse it with `discard`).
 */
final class Drained private[http] (val bytesRead: Long) {

  /** Answers the request after the body was fully consumed. */
  def respond(response: Response | Halt): BodyResult =
    BodyResult.Consumed(response, bytesRead)
}

/**
 * Terminal token: the handler refused the body without reading it. The engine
 * still makes the connection's framing correct (drain for HTTP/1.1 keep-alive,
 * reset for HTTP/2 once the response is on the wire).
 */
final class Discarded private[http] (val response: Response, val bytesRead: Long) {

  /** The response the handler refused with. */
  def answer: Response = response
}
