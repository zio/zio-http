package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class DeletePetInput(
  petId: String,
)

object DeletePetInput {
  implicit val schema: Schema[DeletePetInput] = Schema.derived
}
