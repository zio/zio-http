package zio.http

import zio.blocks.schema.Schema

/**
 * Backoff schedule for [[RetryPolicy]].
 *
 * `Fixed` waits a constant delay on every retry. `Exponential` starts at
 * `initialDelayMillis` and multiplies by `factor` per retry, capped at
 * `maxDelayMillis`. Delays are non-negative and `factor` must be positive and
 * finite; invalid values fail fast with [[IllegalArgumentException]] at
 * construction time.
 */
sealed trait RetryBackoff {

  /**
   * Delay in milliseconds before retry number `attempt` (0-based: `0` is the
   * first retry after the initial attempt failed).
   */
  def delayFor(attempt: Int): Long
}

object RetryBackoff {

  final case class Fixed(delayMillis: Long = 0L) extends RetryBackoff {
    if (delayMillis < 0L)
      throw new IllegalArgumentException(s"RetryBackoff.Fixed.delayMillis must be >= 0, got $delayMillis")

    def delayFor(attempt: Int): Long = {
      if (attempt < 0)
        throw new IllegalArgumentException(s"RetryBackoff attempt must be >= 0, got $attempt")
      delayMillis
    }
  }

  final case class Exponential(
    initialDelayMillis: Long = 100L,
    factor: Double = 2.0,
    maxDelayMillis: Long = 10000L,
  ) extends RetryBackoff {
    if (initialDelayMillis < 0L)
      throw new IllegalArgumentException(
        s"RetryBackoff.Exponential.initialDelayMillis must be >= 0, got $initialDelayMillis",
      )
    if (maxDelayMillis < 0L)
      throw new IllegalArgumentException(
        s"RetryBackoff.Exponential.maxDelayMillis must be >= 0, got $maxDelayMillis",
      )
    if (maxDelayMillis < initialDelayMillis)
      throw new IllegalArgumentException(
        s"RetryBackoff.Exponential.maxDelayMillis ($maxDelayMillis) must be >= initialDelayMillis ($initialDelayMillis)",
      )
    if (!(factor > 0.0) || factor.isInfinite || factor.isNaN)
      throw new IllegalArgumentException(s"RetryBackoff.Exponential.factor must be positive and finite, got $factor")

    def delayFor(attempt: Int): Long = {
      if (attempt < 0)
        throw new IllegalArgumentException(s"RetryBackoff attempt must be >= 0, got $attempt")
      if (initialDelayMillis == 0L) 0L
      else {
        val raw = initialDelayMillis.toDouble * math.pow(factor, attempt.toDouble)
        if (raw.isNaN || raw.isInfinite || raw >= maxDelayMillis.toDouble) maxDelayMillis
        else raw.toLong
      }
    }
  }

  implicit val fixedSchema: Schema[Fixed]             = Schema.derived[Fixed]
  implicit val exponentialSchema: Schema[Exponential] = Schema.derived[Exponential]
  implicit val schema: Schema[RetryBackoff]           = Schema.derived[RetryBackoff]
}

/**
 * Client retry policy for [[ClientMiddleware.retry]].
 *
 * `attempt` arguments are 0-based retry indices: `0` means the first retry
 * after the initial send failed. A policy with `maxRetries = N` therefore makes
 * at most `1 + N` send attempts.
 *
 * Idempotency follows RFC 9110: `GET`, `HEAD`, `OPTIONS`, `TRACE`, `PUT` and
 * `DELETE` are idempotent and retryable by default. `POST` and `PATCH` are only
 * retryable when `idempotentOnly = false`; unknown/aggregate methods
 * (`CONNECT`, `ANY`, `Methods`) are never retried. Invalid configuration fails
 * fast with [[IllegalArgumentException]].
 */
final case class RetryPolicy(
  maxRetries: Int = 3,
  backoff: RetryBackoff = RetryBackoff.Exponential(),
  idempotentOnly: Boolean = true,
) {
  if (maxRetries < 0)
    throw new IllegalArgumentException(s"RetryPolicy.maxRetries must be >= 0, got $maxRetries")

  /**
   * Whether `attempt` (0-based retry index) should be attempted for `method`.
   * Also enforces the method's idempotency class under `idempotentOnly`.
   */
  def shouldRetry(method: Method, attempt: Int): Boolean =
    attempt >= 0 && attempt < maxRetries && methodAllowed(method)

  /** Delay in milliseconds before retry number `attempt` (0-based). */
  def delayMillis(attempt: Int): Long = {
    if (attempt < 0)
      throw new IllegalArgumentException(s"RetryPolicy.delayMillis attempt must be >= 0, got $attempt")
    backoff.delayFor(attempt)
  }

  private def methodAllowed(method: Method): Boolean =
    method match {
      case Method.GET | Method.HEAD | Method.OPTIONS | Method.TRACE | Method.PUT | Method.DELETE =>
        true
      case Method.POST | Method.PATCH                                                            =>
        !idempotentOnly
      case _                                                                                     =>
        false
    }
}

object RetryPolicy {

  /** Alias so callers can write `RetryPolicy.Backoff.Fixed(...)`. */
  type Backoff = RetryBackoff

  /** Companion alias for `RetryPolicy.Backoff.Fixed(...)`. */
  val Backoff: RetryBackoff.type = RetryBackoff

  implicit val schema: Schema[RetryPolicy] = Schema.derived[RetryPolicy]
}
