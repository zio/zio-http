# Generate Code from an OpenAPI Spec — companion project

Runnable code for the guide [How to Generate Server and Client Code from an OpenAPI Spec](../docs/guides/generate-code-from-openapi.md).

| File                                                   | What it is                                                           |
|--------------------------------------------------------|----------------------------------------------------------------------|
| `src/main/openapi/petstore.yaml`                       | The OpenAPI spec the code is generated from                          |
| `project/plugins.sbt`                                  | Puts `zio-http-gen` and `zio-json-yaml` on the build's classpath     |
| `build.sbt`                                            | The `sourceGenerators` task that runs the generator on every compile |
| `src/main/scala/example/petstore/PetStoreServer.scala` | A server that implements the generated endpoints                     |
| `src/main/scala/example/petstore/PetStoreClient.scala` | A client that calls the server through the generated endpoints       |

The generated sources are written to `target/scala-2.13/src_managed/main/openapi/`. They are not checked in: `sbt compile` writes them again from the spec.

Start the server (it listens on port 8080; stop it with Ctrl+C):

```bash
sbt "runMain example.petstore.PetStoreServer"
```

In another terminal, run the client:

```bash
sbt "runMain example.petstore.PetStoreClient"
```
