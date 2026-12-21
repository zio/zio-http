package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class CreatePetInput(
  age: Option[Int],
  name: String,
  species: Species,
  tags: Option[Chunk[String]],
)

object CreatePetInput {
  implicit val schema: Schema[CreatePetInput] = Schema.derived
}
