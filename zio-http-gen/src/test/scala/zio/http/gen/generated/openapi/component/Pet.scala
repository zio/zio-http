package zio.http.gen.generated.openapi.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class Pet(
  id: Long,
  name: String,
  pet_age: Option[Int],
  status: PetStatus,
  tags: Option[Chunk[String]],
)

object Pet {
  implicit val schema: Schema[Pet] = Schema.derived
}
