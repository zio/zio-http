---
id: dev-mode
title: "Dev / Preprod / Prod Modes"
---

ZIO HTTP provides a simple built-in notion of application "mode" so you can adapt behavior (e.g. enable extra diagnostics in development, stricter settings in production, other routes, different error handling) without wiring your own config keys everywhere.

The available modes are:

- `Mode.Dev` (development)
- `Mode.Preprod` (a staging / pre‑production environment)
- `Mode.Prod` (production, the default if nothing is configured)

ZIO HTTP itself uses the mode in two places. In `Mode.Dev`, error responses include the error message and the stack trace by default, and a 404 response to a request that accepts HTML lists the available routes.

## Reading the Current Mode

Use any of the following helpers:

```scala mdoc:compile-only
import zio.http.Mode

// Full value
def m: Mode = Mode.current

// Convenience booleans
val isDev     = Mode.isDev
val isPreprod = Mode.isPreprod
val isProd    = Mode.isProd
```

## Configuring the Mode

The mode is determined in this precedence order:

1. JVM System Property: `-Dzio.http.mode=<dev|preprod|prod>`
2. Environment Variable: `ZIO_HTTP_MODE=<dev|preprod|prod>`
3. Fallback: `prod`

Examples:

```bash
# Using a JVM system property (when `run` is forked, set it with `javaOptions` instead)
sbt -Dzio.http.mode=preprod run

# Using an environment variable (takes effect if the system property is NOT set)
ZIO_HTTP_MODE=prod sbt run
```

Mode names are matched ignoring case. Unknown values, including an empty string, cause a warning on stderr and the mode falls back to `prod`.

## Typical Use Cases

You can branch on the mode to enable / disable features:

```scala mdoc:compile-only
import zio._
import zio.http._

val extraRoutes: Routes[Any, Nothing] =
  if (Mode.isDev) Routes.empty  // In real code: SwaggerUI.routes("docs", OpenAPI.empty)
  else Routes.empty

val baseRoutes: Routes[Any, Nothing] = Routes(
  Method.GET / "health" -> handler(Response.ok)
)

val appRoutes = baseRoutes ++ extraRoutes
```

Or adapt server config:

```scala mdoc:compile-only
import zio._
import zio.http._

val serverConfig =
  if (Mode.isProd) Server.Config.default
    .requestDecompression(true)
  else Server.Config.default          // lighter config in dev
```

## Testing Modes

Inside tests you generally want to *temporarily* switch the mode to verify conditional behavior. The `zio-http-testkit` module provides aspects in `zio.http.HttpTestAspect` (see [HttpTestAspect](../reference/zio-http-testkit/http-test-aspect.md)):

- `HttpTestAspect.devMode`
- `HttpTestAspect.preprodMode`
- `HttpTestAspect.prodMode`

Each aspect sets the `zio.http.mode` system property for the duration of the test and sets it back to the previous mode afterward. If the property was not set before the test, it stays set to the previous mode's name (for example `Prod`). This allows you to write tests that depend on specific modes without affecting other tests.

Example:

```scala mdoc:passthrough
import utils._

printSource("zio-http-example-testing/src/test/scala/example/testing/GuideModeExamplesSpec.scala")
```

([source](https://github.com/zio/zio-http/blob/main/zio-http-example-testing/src/test/scala/example/testing/GuideModeExamplesSpec.scala))

### Why `TestAspect.sequential`?

The mode is stored per JVM. When you apply different mode aspects to multiple tests in the **same suite**, running them in parallel could cause races (e.g. one test reads prod while another just switched to preprod). Adding `@@ TestAspect.sequential` ensures the suite’s tests execute one after another so each mode override is isolated.

If every test suite uses only one mode (or you wrap all tests in a single aspect at the suite level), sequential execution is not strictly necessary. It is required only when multiple tests in the same suite each apply different mode aspects.

## Quick Reference

| Task | How |
|------|-----|
| Read current mode | `Mode.current` |
| Check if dev | `Mode.isDev` |
| Run in preprod | `-Dzio.http.mode=preprod` or `ZIO_HTTP_MODE=preprod` |
| Override in a test | `test("...") { ... } @@ HttpTestAspect.prodMode` |
| Avoid race conditions | Apply `@@ TestAspect.sequential` to suite when multiple mode aspects are used |

## When *Not* to Use Mode

For complex environment-dependent configuration (database URLs, secrets, feature flags) prefer a dedicated configuration service (e.g. `zio-config`).
