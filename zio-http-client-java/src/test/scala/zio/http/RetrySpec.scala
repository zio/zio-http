package zio.http

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.streams.Stream
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._

/**
 * Retry policy validation/schema, pure retry decisions and backoff math, and
 * [[ClientMiddleware.retry]] behavior on stubs plus a loopback integration.
 */
object RetrySpec extends ZIOSpecDefault {

  def spec = suite("RetrySpec")(
    suite("RetryPolicy")(
      test("defaults are validated and Schema round-trips Fixed/Exponential policies") {
        val fixed      = RetryPolicy(maxRetries = 2, backoff = RetryBackoff.Fixed(50L), idempotentOnly = true)
        val exp        = RetryPolicy(
          maxRetries = 4,
          backoff = RetryPolicy.Backoff.Exponential(25L, 1.5, 500L),
          idempotentOnly = false,
        )
        val fixedBack  = RetryPolicy.schema.fromDynamicValue(RetryPolicy.schema.toDynamicValue(fixed))
        val expBack    = RetryPolicy.schema.fromDynamicValue(RetryPolicy.schema.toDynamicValue(exp))
        val backoffExp = RetryBackoff.schema.fromDynamicValue(RetryBackoff.schema.toDynamicValue(exp.backoff))
        val json       = RetryPolicy.schema.toDynamicValue(exp).toJson.toString
        assertTrue(
          RetryPolicy().maxRetries == 3,
          RetryPolicy().idempotentOnly,
          fixedBack == Right(fixed),
          expBack == Right(exp),
          backoffExp == Right(exp.backoff),
          json.contains("maxRetries"),
          json.contains("backoff"),
          json.contains("idempotentOnly"),
          json.contains("Exponential"),
        )
      },
      test("rejects invalid maxRetries, negative delays and invalid exponential settings") {
        assertTrue(
          rejects(RetryPolicy(maxRetries = -1)),
          rejects(RetryBackoff.Fixed(-1L)),
          rejects(RetryBackoff.Exponential(initialDelayMillis = -1L)),
          rejects(RetryBackoff.Exponential(maxDelayMillis = -1L)),
          rejects(RetryBackoff.Exponential(initialDelayMillis = 100L, maxDelayMillis = 50L)),
          rejects(RetryBackoff.Exponential(factor = 0.0)),
          rejects(RetryBackoff.Exponential(factor = -2.0)),
          rejects(RetryBackoff.Exponential(factor = Double.NaN)),
          rejects(RetryBackoff.Exponential(factor = Double.PositiveInfinity)),
        )
      },
      test("shouldRetry enforces maxRetries and the RFC 9110 idempotent method set") {
        val policy          = RetryPolicy(maxRetries = 2)
        val idempotent      = List(
          Method.GET,
          Method.HEAD,
          Method.OPTIONS,
          Method.TRACE,
          Method.PUT,
          Method.DELETE,
        )
        val nonIdempotent   = RetryPolicy(maxRetries = 1, idempotentOnly = false)
        val aggregateMethod = Method.GET #| Method.POST
        assertTrue(
          idempotent.forall(method => policy.shouldRetry(method, 0) && policy.shouldRetry(method, 1)),
          idempotent.forall(method => !policy.shouldRetry(method, 2) && !policy.shouldRetry(method, -1)),
          !policy.shouldRetry(Method.POST, 0),
          !policy.shouldRetry(Method.PATCH, 0),
          nonIdempotent.shouldRetry(Method.POST, 0),
          nonIdempotent.shouldRetry(Method.PATCH, 0),
          !nonIdempotent.shouldRetry(Method.POST, 1),
          !nonIdempotent.shouldRetry(Method.CONNECT, 0),
          !nonIdempotent.shouldRetry(Method.ANY, 0),
          !nonIdempotent.shouldRetry(aggregateMethod, 0),
        )
      },
      test("delayMillis computes fixed and capped exponential backoff") {
        val fixed = RetryPolicy(backoff = RetryBackoff.Fixed(25L))
        val exp   = RetryPolicy(backoff = RetryBackoff.Exponential(100L, 2.0, 350L))
        val frac  = RetryPolicy(backoff = RetryBackoff.Exponential(50L, 1.5, 1000L))
        val zero  = RetryPolicy(backoff = RetryBackoff.Exponential(0L, 2.0, 100L))
        assertTrue(
          fixed.delayMillis(0) == 25L,
          fixed.delayMillis(9) == 25L,
          exp.delayMillis(0) == 100L,
          exp.delayMillis(1) == 200L,
          exp.delayMillis(2) == 350L,
          exp.delayMillis(20) == 350L,
          frac.delayMillis(2) == 112L,
          zero.delayMillis(5) == 0L,
          rejects(fixed.delayMillis(-1)),
        )
      },
    ),
    suite("ClientMiddleware.retry")(
      test("retries transport failures until a response succeeds") {
        val calls         = new AtomicInteger(0)
        val flaky: Client = new Client {
          def send(request: Request): Response = {
            val attempt = calls.incrementAndGet()
            if (attempt <= 2) throw new IOException(s"boom-$attempt")
            Response.text("retried-ok")
          }
        }
        val wrapped       =
          flaky @@ ClientMiddleware.retry(RetryPolicy(maxRetries = 3, backoff = RetryBackoff.Fixed(1L)))
        val response      = wrapped.send(Request.get(URL.root))
        val body          = new String(response.body.toArray, StandardCharsets.UTF_8)
        assertTrue(response.status == Status.Ok, body == "retried-ok", calls.get() == 3)
      },
      test("stops after maxRetries and rethrows the final failure") {
        val calls           = new AtomicInteger(0)
        val failing: Client = new Client {
          def send(request: Request): Response = {
            val attempt = calls.incrementAndGet()
            throw new IOException(s"fail-$attempt")
          }
        }
        val wrapped         =
          failing @@ ClientMiddleware.retry(RetryPolicy(maxRetries = 2, backoff = RetryBackoff.Fixed(1L)))
        val failure         =
          try {
            wrapped.send(Request.get(URL.root))
            null
          } catch {
            case error: Throwable => error
          }
        assertTrue(
          calls.get() == 3,
          failure != null && failure.isInstanceOf[IOException] && failure.getMessage == "fail-3",
        )
      },
      test("sleeps the configured backoff between retries") {
        val failing: Client = new Client {
          def send(request: Request): Response = throw new IOException("slow-fail")
        }
        val wrapped         =
          failing @@ ClientMiddleware.retry(RetryPolicy(maxRetries = 2, backoff = RetryBackoff.Fixed(60L)))
        val start           = java.lang.System.nanoTime()
        val failure         =
          try {
            wrapped.send(Request.get(URL.root))
            null
          } catch {
            case error: Throwable => error
          }
        val elapsedMillis   = (java.lang.System.nanoTime() - start) / 1000000L
        assertTrue(
          failure != null && failure.isInstanceOf[IOException],
          elapsedMillis >= 100L,
        )
      },
      test("does not retry POST/PATCH by default but retries them when idempotentOnly=false") {
        val postCalls     = new AtomicInteger(0)
        val postFailing   = new Client {
          def send(request: Request): Response = {
            postCalls.incrementAndGet()
            throw new IOException("post-fail")
          }
        }
        val strict        = postFailing @@ ClientMiddleware.retry(
          RetryPolicy(maxRetries = 3, backoff = RetryBackoff.Fixed(1L)),
        )
        val strictFailure =
          try {
            strict.send(Request.post(URL.root, Body.fromString("payload")))
            null
          } catch {
            case error: Throwable => error
          }

        val allowedCalls   = new AtomicInteger(0)
        val allowedFailing = new Client {
          def send(request: Request): Response = {
            val attempt = allowedCalls.incrementAndGet()
            if (attempt <= 2) throw new IOException(s"allowed-$attempt")
            Response.text("post-retried-ok")
          }
        }
        val permissive     = allowedFailing @@ ClientMiddleware.retry(
          RetryPolicy(maxRetries = 3, backoff = RetryBackoff.Fixed(1L), idempotentOnly = false),
        )
        val response       = permissive.send(Request.post(URL.root, Body.fromString("payload")))
        val body           = new String(response.body.toArray, StandardCharsets.UTF_8)
        assertTrue(
          postCalls.get() == 1,
          strictFailure != null && strictFailure.isInstanceOf[IOException],
          allowedCalls.get() == 3,
          response.status == Status.Ok,
          body == "post-retried-ok",
        )
      },
      test("skips retry when the request body is not replayable") {
        val nonReplayable   = Body.fromStream(
          Stream.unfold(0) { index =>
            if (index < 3) Some((('a' + index).toByte, index + 1)) else None
          },
        )
        val calls           = new AtomicInteger(0)
        val failing: Client = new Client {
          def send(request: Request): Response = {
            calls.incrementAndGet()
            throw new IOException("body-fail")
          }
        }
        val wrapped         =
          failing @@ ClientMiddleware.retry(RetryPolicy(maxRetries = 3, backoff = RetryBackoff.Fixed(1L)))
        val failure         =
          try {
            wrapped.send(Request.put(URL.root, nonReplayable))
            null
          } catch {
            case error: Throwable => error
          }

        val replayCalls    = new AtomicInteger(0)
        val replayFailing  = new Client {
          def send(request: Request): Response = {
            val attempt = replayCalls.incrementAndGet()
            if (attempt <= 2) throw new IOException(s"replay-$attempt")
            Response.text("replayed")
          }
        }
        val replayWrapped  =
          replayFailing @@ ClientMiddleware.retry(RetryPolicy(maxRetries = 3, backoff = RetryBackoff.Fixed(1L)))
        val replayResponse = replayWrapped.send(Request.put(URL.root, Body.fromString("replayable-body")))
        assertTrue(
          calls.get() == 1,
          failure != null && failure.isInstanceOf[IOException],
          replayCalls.get() == 3,
          replayResponse.status == Status.Ok,
        )
      },
      test("never retries ResponseBodyTooLarge or IllegalArgumentException") {
        val errors   = List[Throwable](ResponseBodyTooLarge(128L), new IllegalArgumentException("bad-input"))
        val outcomes = errors.map { error =>
          val calls   = new AtomicInteger(0)
          val failing = new Client {
            def send(request: Request): Response = {
              calls.incrementAndGet()
              throw error
            }
          }
          val wrapped = failing @@ ClientMiddleware.retry(
            RetryPolicy(maxRetries = 3, backoff = RetryBackoff.Fixed(1L)),
          )
          val caught  =
            try {
              wrapped.send(Request.get(URL.root))
              null
            } catch {
              case failure: Throwable => failure
            }
          (calls.get(), caught eq error)
        }
        assertTrue(outcomes.forall { case (callCount, sameError) => callCount == 1 && sameError })
      },
      test("composes with other middleware through andThen and @@") {
        val calls         = new AtomicInteger(0)
        val flaky: Client = new Client {
          def send(request: Request): Response = {
            if (calls.incrementAndGet() == 1) throw new IOException("first-fail")
            Response.text("composed-ok")
          }
        }
        val observed      = new AtomicInteger(0)
        val observer      = ClientMiddleware { client =>
          new Client {
            def send(request: Request): Response = {
              observed.incrementAndGet()
              client.send(request)
            }
          }
        }
        val policy        = RetryPolicy(maxRetries = 1, backoff = RetryBackoff.Fixed(1L))
        val middleware    = ClientMiddleware.retry(policy).andThen(observer)
        val wrapped       = flaky @@ middleware
        val response      = wrapped.send(Request.get(URL.root))
        val body          = new String(response.body.toArray, StandardCharsets.UTF_8)
        assertTrue(observed.get() == 1, calls.get() == 2, response.status == Status.Ok, body == "composed-ok")
      },
      test("retries a flaky wrapper over a real LoomH2ClientDriver against a LoomServer") {
        val routes = Routes(
          Route(
            RoutePattern(Method.GET, "/ok"),
            handler { (_: Request) => responseAsResult(Response.text("retry-ok")) },
          ),
        )
        val handle = LoomServer(Connector(bind = BindAddress.localhost(0))).serve(routes, Context.empty)
        try {
          val boundPort = handle.bindings.head.address match {
            case BoundAddress.Tcp(_, value) => value
            case other                      => throw new AssertionError("Expected TCP binding but found: " + other)
          }
          val real      = LoomH2ClientDriver(ClientConfig())
          val calls     = new AtomicInteger(0)
          val flaky     = new Client {
            def send(request: Request): Response = {
              if (calls.incrementAndGet() == 1) throw new IOException("injected transport failure")
              real.send(request)
            }
          }
          val wrapped   = flaky @@ ClientMiddleware.retry(
            RetryPolicy(maxRetries = 1, backoff = RetryBackoff.Fixed(1L)),
          )
          val response  = wrapped.send(Request.get(absUrl(s"http://127.0.0.1:$boundPort/ok")))
          val body      = new String(response.body.toArray, StandardCharsets.UTF_8)
          assertTrue(response.status == Status.Ok, body == "retry-ok", calls.get() == 2)
        } finally handle.shutdownAndWait()
      },
    ),
  ) @@ sequential

  private def rejects(thunk: => Any): Boolean =
    try {
      thunk
      false
    } catch {
      case _: IllegalArgumentException => true
    }

  private def absUrl(raw: String): URL =
    URL.parse(raw).fold(err => throw new IllegalArgumentException("Invalid test URL: " + err), identity)
}
