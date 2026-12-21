package zio.http.gen.generated.grpc.example.greeter

import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class HelloRequestContext(
  trace_id: String,
)

object HelloRequestContext {
  implicit val schema: Schema[HelloRequestContext] = Schema.derived
}
