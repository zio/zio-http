package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class CreatePetOutput(
  pet: Pet,
)

object CreatePetOutput {
  implicit val schema: Schema[CreatePetOutput] = Schema.derived
}
