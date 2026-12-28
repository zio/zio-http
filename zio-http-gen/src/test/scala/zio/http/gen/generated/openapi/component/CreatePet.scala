package zio.http.gen.generated.openapi.component

import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class CreatePet(
  name: String,
  tag: Option[String],
)

object CreatePet {
  implicit val schema: Schema[CreatePet] = Schema.derived
}
