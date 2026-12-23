package zio.http.gen.generated.smithy.component

import zio.blocks.chunk.Chunk
import zio.blocks.schema.*
import zio.blocks.schema.Schema

sealed trait Species
object Species {
  implicit val schema: Schema[Species] = Schema.derived
  case class BIRD() extends Species

  object BIRD {
    implicit val schema: Schema[BIRD] = Schema.derived
  }
  case class CAT() extends Species

  object CAT {
    implicit val schema: Schema[CAT] = Schema.derived
  }
  case class DOG() extends Species

  object DOG {
    implicit val schema: Schema[DOG] = Schema.derived
  }
  case class FISH() extends Species

  object FISH {
    implicit val schema: Schema[FISH] = Schema.derived
  }
  case class OTHER() extends Species

  object OTHER {
    implicit val schema: Schema[OTHER] = Schema.derived
  }
  case class REPTILE() extends Species

  object REPTILE {
    implicit val schema: Schema[REPTILE] = Schema.derived
  }
}
