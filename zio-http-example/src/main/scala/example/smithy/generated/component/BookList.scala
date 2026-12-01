package example.smithy.generated.component

import zio.Chunk

import zio.schema._

case class BookList(
  books: Chunk[Book],
)
object BookList {
  implicit val codec: Schema[BookList] = DeriveSchema.gen[BookList]
}
