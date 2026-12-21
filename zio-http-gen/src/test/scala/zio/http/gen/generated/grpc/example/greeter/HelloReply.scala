package zio.http.gen.generated.grpc.example.greeter

import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class HelloReply(
  message: String,
  context: Option[HelloRequestContext],
)

object HelloReply {
  implicit val schema: Schema[HelloReply] = Schema.derived
}
