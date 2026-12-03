# Endpoints from Protobuf — companion project

Runnable code for the guide [How to Generate Endpoints from Protobuf Files](../docs/guides/generate-endpoints-from-protobuf.md).

The build runs the `sbt-zio-http-grpc` protoc plugin on the files in `src/main/protobuf/`. ScalaPB generates the message case classes, and the plugin generates the `Inventory` endpoints and their schemas, all in the package `shop.inventory`.

| File                                                         | What it is                                       |
|--------------------------------------------------------------|--------------------------------------------------|
| `project/plugins.sbt`                                        | sbt-protoc, ScalaPB, and `sbt-zio-http-grpc`     |
| `build.sbt`                                                  | The two protoc targets                           |
| `src/main/protobuf/inventory.proto`                          | The `Inventory` service and its messages         |
| `src/main/protobuf/package.proto`                            | ScalaPB options for the `shop` package           |
| `src/main/scala/example/protobuf/InventoryServer.scala`      | Serves the generated endpoints on port 8080      |
| `src/main/scala/example/protobuf/InventoryClient.scala`      | Calls the server with the same endpoints         |

Start the server (stop it with Ctrl+C):

```bash
sbt "runMain example.protobuf.InventoryServer"
```

In a second terminal, run the client:

```bash
sbt "runMain example.protobuf.InventoryClient"
```

To see the generated code, run `sbt compile` and open `target/scala-2.13/src_managed/main/scalapb/shop/inventory/`.
