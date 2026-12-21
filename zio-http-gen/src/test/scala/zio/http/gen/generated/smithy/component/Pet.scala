package zio.http.gen.generated.smithy.component

import java.time.Instant
import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class Pet(
  age: Option[Int],
  createdAt: Instant,
  id: String,
  name: String,
  species: Species,
  tags: Option[Chunk[String]],
)

object Pet {
  implicit val schema: Schema[Pet] = Schema.derived
}
