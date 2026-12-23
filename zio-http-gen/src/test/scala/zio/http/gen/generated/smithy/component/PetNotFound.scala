package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class PetNotFound(
  message: String,
  petId: Option[String],
)

object PetNotFound {
  implicit val schema: Schema[PetNotFound] = Schema.derived
}
