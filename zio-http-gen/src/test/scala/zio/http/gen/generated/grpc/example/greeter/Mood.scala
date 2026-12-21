package zio.http.gen.generated.grpc.example.greeter

import zio.blocks.schema.*
import zio.blocks.schema.Modifier
import zio.blocks.schema.Schema

sealed trait Mood
object Mood {
  implicit val schema: Schema[Mood] = Schema.derived
  @Modifier.rename("MOOD_UNSPECIFIED")
  case class MOODUNSPECIFIED() extends Mood

  object MOODUNSPECIFIED {
    implicit val schema: Schema[MOODUNSPECIFIED] = Schema.derived
  }
  @Modifier.rename("MOOD_HAPPY")
  case class MOODHAPPY() extends Mood

  object MOODHAPPY {
    implicit val schema: Schema[MOODHAPPY] = Schema.derived
  }
  @Modifier.rename("MOOD_CALM")
  case class MOODCALM() extends Mood

  object MOODCALM {
    implicit val schema: Schema[MOODCALM] = Schema.derived
  }
}
