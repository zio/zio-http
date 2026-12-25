package zio.http.endpoint.cli

import zio.cli._
import zio.test._

import zio.http.codec.SegmentCodec

object HttpOptionsSpec extends ZIOSpecDefault {

  def parse(segment: SegmentCodec[_], name: String, value: String) =
    HttpOptions.optionsFromSegment(segment).validate(Map(s"--$name" -> List(value)), CliConfig.default)

  override def spec: Spec[Any, Any] =
    suite("HttpOptionsSpec")(
      suite("optionsFromSegment")(
        test("a long segment keeps values above Int.MaxValue") {
          parse(SegmentCodec.long("id"), "id", "5000000000").map(value => assertTrue(value == "5000000000"))
        },
        test("a long segment keeps the Long bounds") {
          for {
            max <- parse(SegmentCodec.long("id"), "id", Long.MaxValue.toString)
            min <- parse(SegmentCodec.long("id"), "id", Long.MinValue.toString)
          } yield assertTrue(max == Long.MaxValue.toString, min == Long.MinValue.toString)
        },
        test("a long segment rejects values above Long.MaxValue") {
          parse(SegmentCodec.long("id"), "id", "9223372036854775808").exit.map(exit => assertTrue(exit.isFailure))
        },
        test("an int segment keeps small values") {
          parse(SegmentCodec.int("id"), "id", "42").map(value => assertTrue(value == "42"))
        },
      ),
    )
}
