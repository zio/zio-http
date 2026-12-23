package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class ListPetsOutput(
  nextToken: Option[String],
  pets: Chunk[Pet],
)

object ListPetsOutput {
  implicit val schema: Schema[ListPetsOutput] = Schema.derived
}
