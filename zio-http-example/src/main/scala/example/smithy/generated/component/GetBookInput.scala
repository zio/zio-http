package example.smithy.generated.component

import zio.schema._

case class GetBookInput(
  id: String,
)
object GetBookInput {
  implicit val codec: Schema[GetBookInput] = DeriveSchema.gen[GetBookInput]
}
