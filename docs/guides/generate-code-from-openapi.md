---
id: generate-code-from-openapi
title: "How to Generate Server and Client Code from an OpenAPI Spec"
sidebar_label: "Code from OpenAPI"
description: "Generate ZIO HTTP endpoints and data types from an OpenAPI spec with zio-http-gen, then implement them as a server and call them as a client."
keywords:
  - "OpenAPI"
  - "Code Generation"
  - "Spec-First API"
  - "zio-http-gen"
  - "EndpointGen"
  - "EndpointExecutor"
---

In this guide, we start from an OpenAPI spec file and end with a running ZIO HTTP server and a client for it, without writing a single endpoint definition by hand. The generator in `zio-http-gen` reads the spec and writes Scala code for it: one `Endpoint` value per operation and one case class per schema. We then implement those endpoints as server routes and call them through an `EndpointExecutor`.

We run the generator from an sbt `sourceGenerators` task, so the code is written again from the spec on every compile, and a change to the spec shows up as a compile error wherever the server or the client no longer fits it.

## The Problem

Some APIs start as a spec, not as code. Another team owns the OpenAPI file, or the API is designed spec-first and reviewed before anyone writes a handler. A Scala service then has to serve that API, or call it, exactly as the spec describes it.

Writing the matching endpoints by hand means reading the spec and copying every path, parameter, request body, response type and status code into Scala. For a spec with a few dozen operations that is hours of typing, and it does not stay correct: when the spec gains a parameter or renames a field, nothing in the Scala code notices. The mismatch shows up at run time, as a 400 response or a decoding failure in production.

Generating the code from the spec removes both problems. The spec stays the single source of truth, and the compiler checks the server and the client against the code generated from it.

:::note
This guide goes from a spec to code. To go the other way, and produce an OpenAPI spec from endpoints you wrote in Scala, see the [From Routes to Declarative Endpoints](./from-routes-to-declarative-endpoints.md) tutorial.
:::

## Prerequisites

The generator runs inside sbt, while sbt compiles the project, so its libraries go on the classpath of the build itself. In sbt, that classpath is set in `project/plugins.sbt`:

```scala mdoc:passthrough
import utils._

printSource("zio-http-example-openapi-codegen/project/plugins.sbt")
```

- `zio-http-gen` contains the generator: `EndpointGen` turns an OpenAPI document into a description of Scala code, and `CodeGen` writes that code to files.
- `zio-json-yaml` reads a YAML spec. A JSON spec does not need it: `OpenAPI.fromJson` reads one with no extra library.

sbt 1.x compiles its build with Scala 2.12, and both libraries are published for Scala 2.12, so this works whatever Scala version the project itself uses.

The project needs only `zio-http`. The generated code uses ZIO Schema to derive its codecs, and `zio-http` already depends on it:

```scala
libraryDependencies += "dev.zio" %% "zio-http" % "@VERSION@"
```

This guide assumes you know what an `Endpoint` is and how `Endpoint#implement` turns one into a route. If not, start with the [From Routes to Declarative Endpoints](./from-routes-to-declarative-endpoints.md) tutorial or the [`Endpoint` reference](../reference/endpoint.md).

## The Spec

The examples use a small pet store API. It has three operations: list the pets, with a `limit` query parameter, create a pet from a JSON body, and get one pet by its id, which responds with a 404 and an error body when no pet has that id. We save it as `src/main/openapi/petstore.yaml`:

```scala mdoc:passthrough
import utils._

printSource("zio-http-example-openapi-codegen/src/main/openapi/petstore.yaml")
```

## Generating the Endpoints on Every Compile

An sbt `sourceGenerators` task is a task that sbt runs before it compiles a project: it writes Scala files, returns them, and sbt compiles them together with the hand-written sources. We add one to `build.sbt` that reads the spec and runs the generator:

```scala mdoc:passthrough
import utils._

printSource("zio-http-example-openapi-codegen/build.sbt")
```

The task does three things:

1. It reads the YAML file into an `OpenAPI` value. `fromYaml` comes from `zio-json-yaml`, and `JsonCodec.jsonDecoder(OpenAPI.schema)` is the decoder that `OpenAPI.fromJson` uses for JSON. For a JSON spec, replace the whole `match` with `OpenAPI.fromJson(IO.read(spec))`, which returns the same `Either[String, OpenAPI]`.
2. `EndpointGen.fromOpenAPI(openAPI)` turns the document into `Code.Files`, a description of the Scala files to write.
3. `CodeGen.writeFiles` writes those files under `outputDir`. `basePackage` is the package the generated code goes into. With `scalafmtPath = None`, the code is written exactly as the generator renders it; pass `Some(path)` with the path of a `.scalafmt.conf` file to format it with Scalafmt first.

The task deletes the output directory before it writes, so a file for an operation that was removed from the spec does not stay behind. It writes into `sourceManaged`, a directory under `target/`, so the generated code is never checked in. Every `sbt compile` writes it again from the spec.

## What the Generator Produces

After `sbt compile`, the generated files are under `target/scala-2.13/src_managed/main/openapi/`. For the pet store spec, the generator writes these five files:

```scala mdoc:passthrough
import zio.http.endpoint.openapi.OpenAPI
import zio.http.gen.openapi.EndpointGen
import zio.http.gen.scala.CodeGen
import zio.json.yaml._
import zio.schema.codec.JsonCodec

val petStoreSpec =
  utils.readSource("zio-http-example-openapi-codegen/src/main/openapi/petstore.yaml", Seq.empty)

val petStoreAPI =
  petStoreSpec.fromYaml[OpenAPI](JsonCodec.jsonDecoder(OpenAPI.schema)).fold(sys.error(_), identity)

CodeGen
  .renderedFiles(EndpointGen.fromOpenAPI(petStoreAPI), "example.petstore.api")
  .toList
  .sortBy(_._1)
  .foreach { case (path, code) =>
    println(s"""```scala title="${path.stripPrefix("/")}"""")
    println(code)
    println("```")
    println()
  }
```

The generator maps the spec to Scala like this:

- **Each schema becomes a case class** in the `component` package, with an implicit `Schema` derived by `DeriveSchema.gen`. The `Schema` is what ZIO HTTP uses to encode and decode the JSON bodies. A property that is not in the schema's `required` list becomes an `Option`, like `tag: Option[String]`.
- **Each path becomes an object** named after the last segment of the path, in a package made of the segments before it. `/pets` becomes the object `Pets` in `example.petstore.api`, and `/pets/{petId}` becomes the object `PetId` in `example.petstore.api.pets`.
- **Each operation becomes an `Endpoint` value** in the object of its path, named after its `operationId`. An operation without an `operationId` is named after its HTTP method, such as `get` or `post`.
- **Each response becomes an output.** Responses with a success status become `out` calls with their status, so `createPet` responds with `201 Created`. Responses with an error status, 4xx or 5xx, become `outError` calls, so `getPet` fails with an `Error` sent as a 404.
- **An `integer` without a `format` becomes a `Long`**, both in the path codec `long("petId")` and in the fields of `Pet`.

Every query parameter is generated as required, whatever its `required` field says in the spec. The spec marks `limit` as optional, but the generated `HttpCodec.query[Long]("limit")` needs it: a server built from it responds to `GET /pets` with 400 Bad Request, and a client built from it always sends `limit`.

## Implementing the Endpoints as a Server

The generated endpoints are ordinary `Endpoint` values, so we implement them like any other: `Endpoint#implement` takes a function from the endpoint's input to a ZIO effect that produces its output, and returns a `Route`. The server below keeps the pets in a `Ref` and serves the three generated endpoints:

```scala mdoc:passthrough
import utils._

printSource("zio-http-example-openapi-codegen/src/main/scala/example/petstore/PetStoreServer.scala")
```

The types of the three handler functions all come from the generated code:

- `Pets.listPets` has the `limit` query parameter as its only input, so its handler takes a `Long` and returns the pets as a `Chunk[Pet]`.
- `Pets.createPet` has a `NewPet` request body as its input and a `Pet` as its output. The `201 Created` status comes from the spec.
- `PetId.getPet` takes the `petId` path segment as a `Long`. Its error type is the generated `Error` case class, so failing the effect with `Error(...)` sends a 404 response with that error as its JSON body.

If the handler returned the wrong type, for example a `List[Pet]` instead of a `Chunk[Pet]` from `listPets`, or failed `getPet` with a `String`, the code would not compile.

Start the server with `sbt "runMain example.petstore.PetStoreServer"` and send it requests:

```
$ curl 'http://localhost:8080/pets?limit=10'
[{"id":1,"name":"Rex","tag":"dog"}]

$ curl -X POST http://localhost:8080/pets -H 'Content-Type: application/json' -d '{"name":"Whiskers","tag":"cat"}'
{"id":2,"name":"Whiskers","tag":"cat"}

$ curl -i http://localhost:8080/pets/42
HTTP/1.1 404 Not Found
content-type: application/json
date: Tue, 01 Dec 2026 19:49:01 GMT
content-length: 34

{"message":"No pet has the id 42"}
```

The JSON bodies use the field names of the spec, because the generated case classes use them as their field names.

A request without `limit` fails to decode, because the generated `listPets` requires the query parameter:

```
$ curl -i http://localhost:8080/pets
HTTP/1.1 400 Bad Request
content-type: text/html
date: Tue, 01 Dec 2026 19:49:01 GMT
content-length: 190

<html><body><h1>Codec Error</h1><p>There was an error en-/decoding the request/response</p><p id="name">MissingQueryParams</p><p id="message">Missing query parameters limit</p></body></html>
```

## Calling the API with the Generated Endpoints

The same generated endpoints describe the API for a client. An `EndpointExecutor` sends endpoint calls to a server through a ZIO HTTP `Client`. Applying a generated endpoint to its input, as in `Pets.listPets(10L)`, builds an invocation, and the executor sends it and decodes the response:

```scala mdoc:passthrough
import utils._

printSource("zio-http-example-openapi-codegen/src/main/scala/example/petstore/PetStoreClient.scala")
```

`executor(PetId.getPet(42L))` fails with the generated `Error` type when the server responds with a 404, and `ZIO#either` turns that failure into a `Left` so the program can print it.

Start a fresh server, then run the client with `sbt "runMain example.petstore.PetStoreClient"`. It prints:

```
created: Pet(2,Whiskers,Some(cat))
pets: Chunk(Pet(1,Rex,Some(dog)),Pet(2,Whiskers,Some(cat)))
pet 42: Left(Error(No pet has the id 42))
```

The client does not need a server written with ZIO HTTP. It calls any server that implements the spec, so the same generated code works for calling a third-party API from its published OpenAPI spec.

## Adjusting the Generated Code

`EndpointGen.fromOpenAPI` takes a second argument, a `Config` that controls how the generator names and types things. `Config.default` turns every option off. A common reason to change it is a spec with `snake_case` property names, which would otherwise become `snake_case` field names in Scala.

The schema below has the properties `full_name` and `birth_date`. With `fieldNamesNormalization` turned on, the generator names the fields `fullName` and `birthDate` and keeps each JSON name in a `@fieldName` annotation, so the JSON still uses `full_name` and `birth_date`:

```scala mdoc:silent
import zio.http.endpoint.openapi.OpenAPI
import zio.http.gen.openapi.{Config, EndpointGen}
import zio.http.gen.scala.CodeGen
import zio.json.yaml._
import zio.schema.codec.JsonCodec

val ownerSpec =
  """|openapi: 3.0.3
     |info:
     |  title: Owners
     |  version: 1.0.0
     |paths: {}
     |components:
     |  schemas:
     |    Owner:
     |      type: object
     |      required: [full_name, birth_date]
     |      properties:
     |        full_name:
     |          type: string
     |        birth_date:
     |          type: string
     |          format: date
     |""".stripMargin

val ownerAPI =
  ownerSpec.fromYaml[OpenAPI](JsonCodec.jsonDecoder(OpenAPI.schema)).fold(sys.error(_), identity)

val config =
  Config.default.copy(
    fieldNamesNormalization = Config.NormalizeFields(enableAutomatic = true, manualOverrides = Map.empty),
  )
```

```scala mdoc:silent
val ownerFiles = CodeGen.renderedFiles(EndpointGen.fromOpenAPI(ownerAPI, config), "example.owners")
```

The spec has no paths, so the map has one file, `component/Owner.scala`. The `date` format of `birth_date` becomes a `java.time.LocalDate`:

```scala mdoc:passthrough
ownerFiles.foreach { case (path, code) =>
  println(s"""```scala title="$path"""")
  println(code)
  println("```")
}
```

In the `sourceGenerators` task, pass the config as the second argument in the same way: `EndpointGen.fromOpenAPI(openAPI, config)`. The other options are listed on the [OpenAPI Config](../reference/configs/openapi-config.md) reference page.

## Running the Example

All the code from this guide is in the standalone sbt project [`zio-http-example-openapi-codegen/`](https://github.com/zio/zio-http/tree/main/zio-http-example-openapi-codegen). From that folder, start the server with `sbt "runMain example.petstore.PetStoreServer"`, and run the client in another terminal with `sbt "runMain example.petstore.PetStoreClient"`. The server listens on port 8080.

## Going Further

- The [OpenAPI Config](../reference/configs/openapi-config.md) reference page lists every option of `Config`.
- The [`Endpoint` reference](../reference/endpoint.md) covers what you can do with the generated endpoints, such as adding middleware or serving their OpenAPI document with Swagger UI.
- [How to Map Domain Errors to HTTP Responses](./map-domain-errors-to-http-responses.md) shows how to turn the errors of your own services into the error types the generated endpoints declare.
- The [`Client` reference](../reference/client.md) explains how to configure the client that `EndpointExecutor` uses.
