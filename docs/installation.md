---
id: installation
title: "Installation"
---

In this guide, we will learn how to get started with a new ZIO HTTP project.

Before we dive in, we should make sure that we have the following on our computer:

* JDK 17 or higher: the published artifacts are compiled for Java 17.
* A build tool such as sbt.
* Scala 2.12, 2.13 or 3. The Scala 3 artifacts are compiled with Scala @SCALA3_VERSION@, so a Scala 3 project needs that version or a later one; an older Scala 3 compiler cannot read them.

## Teach Your Coding Agent Latest ZIO HTTP Knowledge

The `zio-http-knowledge` skill teaches your coding agent to fetch live documentation from ziohttp.com before answering any ZIO HTTP question — so you always get accurate, up-to-date answers, not guesses from stale training data.

To install the skill, we run:

```bash
npx skills add zio/zio-skills --skill zio-http-knowledge
```

**This skill covers:**
- ZIO HTTP core, routing, middleware, streaming, and more
- Fetches current docs from ziohttp.com on ZIO HTTP development questions

## Manual Installation

To use ZIO HTTP, we add the core module to `build.sbt`. It contains the server, the client, routing, the declarative `Endpoint` API with OpenAPI generation, WebSockets, server-sent events and the template DSL:

```scala
// ZIO HTTP: HTTP server and client (JVM)
libraryDependencies += "dev.zio" %% "zio-http" % "@VERSION@"
```

The core module is also published for Scala.js. There it provides the client, which sends requests with the browser's Fetch API, and the `Endpoint` API, but no server. A Scala.js project uses `%%%`:

```scala
// ZIO HTTP for Scala.js: the HTTP client and the Endpoint API in the browser
libraryDependencies += "dev.zio" %%% "zio-http" % "@VERSION@"
```

The guide [How to Call a ZIO HTTP API from Scala.js](guides/call-an-api-from-scala-js.md) shows the complete setup.

### Add-on Modules

Everything else ships as a separate module that depends on `zio-http` and uses the same version. Each one is published for the JVM only. We add only the ones we need:

```scala
// Testkit: TestClient, TestServer and HttpTestAspect for tests
libraryDependencies += "dev.zio" %% "zio-http-testkit" % "@VERSION@" % Test

// Command-line clients generated from Endpoint definitions, built on ZIO CLI
libraryDependencies += "dev.zio" %% "zio-http-cli" % "@VERSION@"

// Datastar SDK: server-driven web UIs over server-sent events
libraryDependencies += "dev.zio" %% "zio-http-datastar-sdk" % "@VERSION@"

// HTMX attributes for the template DSL
libraryDependencies += "dev.zio" %% "zio-http-htmx" % "@VERSION@"

// STOMP frames and codecs for messaging over WebSocket
libraryDependencies += "dev.zio" %% "zio-http-stomp" % "@VERSION@"

// Prometheus metrics: instruments routes and serves a GET /metrics endpoint
libraryDependencies += "dev.zio" %% "zio-http-metrics" % "@VERSION@"

// Code generator: Endpoint definitions and data types from OpenAPI specs and Smithy models
libraryDependencies += "dev.zio" %% "zio-http-gen" % "@VERSION@"
```

The code generator can run from a small program, as above, or from an sbt `sourceGenerators` task, where it goes in `project/plugins.sbt` instead. The protoc plugin for Protobuf files always runs during compilation, so it goes in `project/plugins.sbt`, next to sbt-protoc and ScalaPB:

```scala
// protoc plugin: Endpoint definitions from the services of .proto files
libraryDependencies += "dev.zio" %% "sbt-zio-http-grpc" % "@VERSION@"
```

The guides [How to Generate Server and Client Code from an OpenAPI Spec](guides/generate-code-from-openapi.md), [How to Generate Endpoints from a Smithy Model](guides/generate-endpoints-from-smithy.md) and [How to Generate Endpoints from Protobuf Files](guides/generate-endpoints-from-protobuf.md) show the full build setup for each.

### Shaded Artifacts

ZIO HTTP depends on Netty. When a project also uses another Netty version through a different library, the two can clash on the classpath. For that case, ZIO HTTP and its testkit are also published as shaded artifacts, which contain their own copy of Netty renamed to the `zio.http.shaded.netty` package. A project uses either the plain or the shaded artifacts, never both:

```scala
// ZIO HTTP with its own renamed copy of Netty
libraryDependencies += "dev.zio" %% "zio-http-shaded" % "@VERSION@"

// Testkit for the shaded ZIO HTTP artifact
libraryDependencies += "dev.zio" %% "zio-http-testkit-shaded" % "@VERSION@" % Test
```

## Using g8 Template

To set up a ZIO HTTP project using the provided g8 template we can run the following command on our terminal:

```shell
sbt new zio/zio-http.g8
```

This template includes the following plugins:

* [sbt-native-packager](https://github.com/sbt/sbt-native-packager)
* [scalafmt](https://github.com/scalameta/scalafmt)
* [scalafix](https://github.com/scalacenter/scalafix)
* [sbt-revolver](https://github.com/spray/sbt-revolver)

These dependencies in the g8 template were added to enable an efficient development process.

### Hot-reload Changes (Watch Mode)

[Sbt-revolver](https://github.com/spray/sbt-revolver) can watch application resources for change and automatically re-compile and then re-start the application under development. This provides a fast development-turnaround, the closest we can get to real hot-reloading.

We can start our application from _sbt_ with the following command:

```shell
~reStart
```

Pressing enter will stop watching for changes, but not stop the application. We can use the following command to stop the application (shutdown hooks will not be executed):

```
reStop
```

In case we already have a _sbt_ server running, i.e. to provide our IDE with BSP information, we should use _sbtn_ instead of _sbt_ to run `~reStart`, this lets both _sbt_ sessions share one server.

### Formatting Source Code

Scalafmt will automatically format all source code and assert that all team members use consistent formatting.

### Refactoring and Linting

Scalafix will mainly be used as a linting tool during everyday development, for example by removing unused dependencies or reporting errors for disabled features. Additionally, it can simplify upgrades of Scala versions and dependencies, by executing predefined migration paths.

### SBT Native Packager

The `sbt-native-packager` plugin can package the application in the most popular formats, for example, Docker images, RPM packages, or graalVM native images.
