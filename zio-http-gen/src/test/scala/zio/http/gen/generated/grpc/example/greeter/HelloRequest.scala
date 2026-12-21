package zio.http.gen.generated.grpc.example.greeter

import java.time.Instant
import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class HelloRequest(
  name: String,
  count: Int,
  tags: Chunk[String],
  nickname: Option[String],
  scores: Map[String, Int],
  sent_at: Instant,
  context: Option[HelloRequestContext],
  priority: HelloRequestPriority,
)

object HelloRequest {
  implicit val schema: Schema[HelloRequest] = Schema.derived
}
