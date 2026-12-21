package test.component

import zio.blocks.schema.*
import zio.blocks.schema.Schema

case class ApiError(
  code: Int,
  message: String,
)

object ApiError {
  implicit val schema: Schema[ApiError] = Schema.derived
}
