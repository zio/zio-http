package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class FieldError(
  field: String,
  message: String,
)

object FieldError {
  implicit val schema: Schema[FieldError] = Schema.derived
}
