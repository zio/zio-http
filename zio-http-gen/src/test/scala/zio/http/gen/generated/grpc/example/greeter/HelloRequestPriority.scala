package zio.http.gen.generated.grpc.example.greeter

import zio.blocks.schema.*
import zio.blocks.schema.Modifier
import zio.blocks.schema.Schema

sealed trait HelloRequestPriority
object HelloRequestPriority {
  implicit val schema: Schema[HelloRequestPriority] = Schema.derived
  @Modifier.rename("PRIORITY_UNSPECIFIED")
  case class PRIORITYUNSPECIFIED() extends HelloRequestPriority

  object PRIORITYUNSPECIFIED {
    implicit val schema: Schema[PRIORITYUNSPECIFIED] = Schema.derived
  }
  @Modifier.rename("PRIORITY_HIGH")
  case class PRIORITYHIGH() extends HelloRequestPriority

  object PRIORITYHIGH {
    implicit val schema: Schema[PRIORITYHIGH] = Schema.derived
  }
}
