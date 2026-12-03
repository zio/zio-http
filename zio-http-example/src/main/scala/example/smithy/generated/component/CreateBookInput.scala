package example.smithy.generated.component

import zio.schema._
import zio.schema.annotation.fieldName

case class CreateBookInput(
  @fieldName("published_year") publishedYear: Option[Int],
  author: String,
  title: String,
)
object CreateBookInput {
  implicit val codec: Schema[CreateBookInput] = DeriveSchema.gen[CreateBookInput]
}
