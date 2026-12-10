---
id: index
title: "ZIO HTTP Reference"
sidebar_label: Reference
hide_title: true
hide_table_of_contents: true
description: "Every ZIO HTTP data type and concept: the most used types, common tasks, and every area of the reference with all its pages."
---

import ReferenceIndex from '@site/src/components/ReferenceIndex';

<ReferenceIndex />

The areas of the reference, as a plain list:

- [Overview](overview.md): The core types, Routes, Route, Handler, Server and Client, and how they fit together.
- [Server](server.md): Start a server and configure TLS, binding, compression, timeouts and graceful shutdown.
- [Client](client.md): Send requests, streaming or batched, set headers and URLs, and add client aspects.
- Routing: How a request is matched to a handler: routes, route patterns and path codecs. Pages: [Routes](routing/routes.md), [RoutePattern](routing/route_pattern.md), [PathCodec](routing/path_codec.md).
- [Handler](handler.md): Build handlers from values, effects and streams, and give them status codes and timeouts.
- HTTP Messages: Request, Response and Status, headers and cookies, and the message body. Pages: [Request](request.md), [Response](response/response.md), [Status Codes](response/status.md), [Headers](headers/headers.md), [Message Body](body/body.md).
- [Template DSL](template.md): Write HTML pages in Scala with Template2, checked at compile time, and serve them.
- [Declarative Endpoints](endpoint.md): Describe an endpoint's inputs, outputs and errors as data with Endpoint and HttpCodec.
- Aspects: Middleware and HandlerAspect for cross-cutting concerns, and the ProtocolStack beneath them. Pages: [ProtocolStack](aop/protocol-stack.md), [Middleware](aop/middleware.md), [HandlerAspect](aop/handler_aspect.md).
- [Request-scoped Context](contextual/index.md): Pass values such as the current user from middleware to handlers, through the ZIO environment or a RequestStore.
- [WebSocket](socket/socket.md): Serve WebSocket connections from a handler, and the frames they send and receive.
- [Testing](zio-http-testkit/index.md): Test routes and clients with TestServer, TestClient, TestChannel and HttpTestAspect.
- [Configs](configs/introduction.md): The fields of Server.Config, NettyConfig, ConnectionPoolConfig, the DNS resolver config and the OpenAPI config.
- [Datastar SDK](datastar-sdk/index.md): Server-driven pages with Datastar: its HTML attributes, reading signals, and the events a server sends.

Each type's methods are listed in the [API reference](pathname:///api/).
