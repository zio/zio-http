package example.smithy.generated.component

import zio.schema._

case class SearchBooksInput(
  author: String,
)
object SearchBooksInput {
  implicit val codec: Schema[SearchBooksInput] = DeriveSchema.gen[SearchBooksInput]
}
