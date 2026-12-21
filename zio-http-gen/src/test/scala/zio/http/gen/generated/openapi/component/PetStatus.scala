package zio.http.gen.generated.openapi.component

import zio.blocks.schema.*
import zio.blocks.schema.Modifier
import zio.blocks.schema.Schema

sealed trait PetStatus
object PetStatus {
  implicit val schema: Schema[PetStatus] = Schema.derived
  @Modifier.rename("available")
  case class Available() extends PetStatus

  object Available {
    implicit val schema: Schema[Available] = Schema.derived
  }
  @Modifier.rename("pending")
  case class Pending() extends PetStatus

  object Pending {
    implicit val schema: Schema[Pending] = Schema.derived
  }
  @Modifier.rename("sold")
  case class Sold() extends PetStatus

  object Sold {
    implicit val schema: Schema[Sold] = Schema.derived
  }
}
