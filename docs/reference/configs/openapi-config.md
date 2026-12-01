---
id: openapi
title: "OpenAPI Config"
description: "Reference for the OpenAPI configuration fields used when generating OpenAPI documents in ZIO HTTP."
---

```scala mdoc:passthrough
import zio.http.docs.ConfigReference
import zio.http.gen.openapi

println(ConfigReference.referencePageFor(openapi.Config))
```

To run the generator from an sbt `sourceGenerators` task and pass a `Config` to `EndpointGen.fromOpenAPI`, see [How to Generate Server and Client Code from an OpenAPI Spec](../../guides/generate-code-from-openapi.md).
