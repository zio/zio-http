package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class GetPetInput(
  petId: String,
)

object GetPetInput {
  implicit val schema: Schema[GetPetInput] = Schema.derived
}
