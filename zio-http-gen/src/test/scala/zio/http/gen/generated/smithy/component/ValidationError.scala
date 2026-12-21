package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class ValidationError(
  fieldErrors: Option[Chunk[FieldError]],
  message: String,
)

object ValidationError {
  implicit val schema: Schema[ValidationError] = Schema.derived
}
