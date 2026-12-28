package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class GetPetOutput(
  pet: Pet,
)

object GetPetOutput {
  implicit val schema: Schema[GetPetOutput] = Schema.derived
}
