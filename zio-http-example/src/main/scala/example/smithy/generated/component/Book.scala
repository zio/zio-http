package example.smithy.generated.component

import zio.schema._
import zio.schema.annotation.fieldName

case class Book(
  @fieldName("published_year") publishedYear: Option[Int],
  author: String,
  id: String,
  title: String,
)
object Book {
  implicit val codec: Schema[Book] = DeriveSchema.gen[Book]
}
