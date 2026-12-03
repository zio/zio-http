package example.smithy.generated.component

import zio.schema._

case class BookNotFound(
  message: String,
)
object BookNotFound {
  implicit val codec: Schema[BookNotFound] = DeriveSchema.gen[BookNotFound]
}
