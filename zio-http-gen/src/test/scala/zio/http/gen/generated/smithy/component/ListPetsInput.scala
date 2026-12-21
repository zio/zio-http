package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class ListPetsInput(
  maxResults: Option[Int],
  nextToken: Option[String],
  species: Option[Species],
)

object ListPetsInput {
  implicit val schema: Schema[ListPetsInput] = Schema.derived
}
