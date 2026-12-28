package zio.http

import scala.util.control.NonFatal

trait ClientMiddleware { self =>
  def apply(client: Client): Client

  def andThen(that: ClientMiddleware): ClientMiddleware =
    new ClientMiddleware {
      def apply(client: Client): Client = that(self(client))
    }
}

object ClientMiddleware {
  def apply(f: Client => Client): ClientMiddleware =
    new ClientMiddleware {
      def apply(client: Client): Client = f(client)
    }

  val identity: ClientMiddleware =
    new ClientMiddleware {
      def apply(client: Client): Client = client
    }

  /**
   * Retries transport/header-phase failures according to `policy`.
   *
   * Non-fatal failures (I/O errors, timeouts, ...) are retried only when the
   * policy allows the request method/idempotency class, the retry budget is not
   * exhausted, and the request body is replayable (`knownChunk` defined).
   * [[ResponseBodyTooLarge]] and [[IllegalArgumentException]] are never
   * retried. Backoff is slept on the calling (virtual) thread; the final
   * failure is rethrown unchanged.
   */
  def retry(policy: RetryPolicy): ClientMiddleware =
    apply { client =>
      new Client {
        def send(request: Request): Response = sendWithRetry(client, request, policy)
      }
    }

  private def sendWithRetry(client: Client, request: Request, policy: RetryPolicy): Response = {
    var attempt          = 0
    var result: Response = null
    var finished         = false
    while (!finished) {
      try {
        result = client.send(request)
        finished = true
      } catch {
        case NonFatal(error) if isRetryable(error) =>
          if (policy.shouldRetry(request.method, attempt) && isReplayable(request.body)) {
            val delay = policy.delayMillis(attempt)
            if (delay > 0L) Thread.sleep(delay)
            attempt += 1
          } else throw error
      }
    }
    result
  }

  private def isRetryable(error: Throwable): Boolean =
    error match {
      case _: ResponseBodyTooLarge     => false
      case _: IllegalArgumentException => false
      case NonFatal(_)                 => true
      case _                           => false
    }

  private def isReplayable(body: Body): Boolean =
    body.toStream.knownChunk.isDefined
}
