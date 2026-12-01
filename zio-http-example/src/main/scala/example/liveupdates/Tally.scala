//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"

package example.liveupdates

import zio.schema.{DeriveSchema, Schema}

/**
 * The vote totals of a "tabs or spaces?" poll, shared by every browser that
 * has the page open.
 */
case class Tally(tabs: Int, spaces: Int) {
  def vote(choice: String): Tally = choice match {
    case "tabs"   => copy(tabs = tabs + 1)
    case "spaces" => copy(spaces = spaces + 1)
    case _        => this
  }
}

object Tally {
  val empty: Tally = Tally(0, 0)

  implicit val schema: Schema[Tally] = DeriveSchema.gen
}
