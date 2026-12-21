package zio.http.gen.generated.grpc.example.greeter

import zio.blocks.endpoint.*
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.*
import zio.blocks.schema.Schema
import zio.http.{Method, Status}

object Greeter {

  /**
   * Non-wire gRPC HTTP endpoint descriptor: JSON bodies over application/grpc,
   * NOT wire-compatible gRPC (no protobuf binary framing, HTTP/2 stream
   * semantics, grpc-status/grpc-message trailers, deadlines, metadata, or
   * streaming).
   */
  val SayHello =
    Endpoint(RoutePattern(Method.POST, PathCodec("Greeter/SayHello")))
      .in(MediaType("application", "grpc"), Schema[HelloRequest])
      .out(Status.fromInt(200), MediaType("application", "grpc"), Schema[HelloReply])
}
