package zio.http.codec

import java.util.UUID

import scala.util._

import zio._
import zio.test._

import zio.http._
import zio.http.codec.SegmentCodec.literal

object SegmentCodecSpec extends ZIOSpecDefault {
  private def matches(codec: SegmentCodec[_], segment: String): Boolean =
    codec.matches(Chunk(segment), 0) == 1

  override def spec: Spec[TestEnvironment with Scope, Any] = suite("SegmentCodec")(
    test("combining literals is simplified to a single literal") {
      val combineLitLit = Try(
        "prefix" ~ "suffix",
      )

      val combineIntLitLit = Try(
        int("anInt") ~ "prefix" ~ "suffix",
      )

      val expectedLit: Try[SegmentCodec[Unit]]   = Success(SegmentCodec.Literal("prefixsuffix"))
      val expectedIntLit: Try[SegmentCodec[Int]] = Success(
        SegmentCodec.Combined(
          SegmentCodec.IntSeg("anInt"),
          SegmentCodec.Literal("prefixsuffix"),
          Combiner.combine[Int, Unit].asInstanceOf[Combiner.WithOut[Int, Unit, Int]],
        ),
      )
      assertTrue(
        combineLitLit == expectedLit,
        combineIntLitLit == expectedIntLit,
      )
    },
    test("Can't combine two string extracting segments") {
      val combineStrStr    = Try(
        string("aString") ~ string("anotherString"),
      )
      val expectedErrorMsg = "Cannot combine two string segments. Their names are aString and anotherString"
      assertTrue(combineStrStr.failed.toOption.map(_.getMessage).contains(expectedErrorMsg))
    },
    test("Can't combine two int extracting segments") {
      val combineIntInt     = Try(
        int("anInt") ~ int("anotherInt"),
      )
      val combineUUIDIntInt = Try(
        uuid("aUUID") ~ int("anInt") ~ int("anotherInt"),
      )
      val expectedErrorMsg  = "Cannot combine two numeric segments. Their names are anInt and anotherInt"
      assertTrue(
        combineIntInt.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
        combineUUIDIntInt.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
      )
    },
    test("Can't combine two long extracting segments") {
      val combineLongLong  = Try(
        long("aLong") ~ long("anotherLong"),
      )
      val uuidLongLong     = Try(
        uuid("aUUID") ~ long("aLong") ~ long("anotherLong"),
      )
      val expectedErrorMsg = "Cannot combine two numeric segments. Their names are aLong and anotherLong"
      assertTrue(
        combineLongLong.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
        uuidLongLong.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
      )
    },
    test("Can't combine an int and a long extracting segment") {
      val combineIntLong   = Try(
        int("anInt") ~ long("aLong"),
      )
      val uuidIntLong      = Try(
        uuid("aUUID") ~ int("anInt") ~ long("aLong"),
      )
      val expectedErrorMsg = "Cannot combine two numeric segments. Their names are anInt and aLong"
      assertTrue(
        combineIntLong.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
        uuidIntLong.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
      )
    },
    test("Can't combine a long and an int extracting segment") {
      val combineLongInt   = Try(
        long("aLong") ~ int("anInt"),
      )
      val uuidLongInt      = Try(
        uuid("aUUID") ~ long("aLong") ~ int("anInt"),
      )
      val expectedErrorMsg = "Cannot combine two numeric segments. Their names are aLong and anInt"
      assertTrue(
        combineLongInt.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
        uuidLongInt.failed.toOption.map(_.getMessage).contains(expectedErrorMsg),
      )
    },
    suite("matches")(
      test("uuid successful matches") {
        val codec = SegmentCodec.uuid("entityId")
        val uuid  = new UUID(101, 304)
        val path  = Chunk("api", uuid.toString())
        assertTrue(codec.matches(path, 1) == 1)
      },
      test("int") {
        val codec = SegmentCodec.int("id")
        val valid = List("0", "7", "12", "-5", "00000000012", "2147483647", "-2147483648")
        val other = List("", "-", "--5", "x", "-x", "abc", "12x", "1x2", "2147483648", "-2147483649", "99999999999")
        assertTrue(
          valid.filter(matches(codec, _)) == valid,
          other.filter(matches(codec, _)) == Nil,
        )
      },
      test("long") {
        val codec = SegmentCodec.long("id")
        val valid =
          List("0", "7", "12", "-5", "00000000000000000012", "9223372036854775807", "-9223372036854775808")
        val other =
          List("", "-", "x", "abc", "12x", "9223372036854775808", "-9223372036854775809", "99999999999999999999")
        assertTrue(
          valid.filter(matches(codec, _)) == valid,
          other.filter(matches(codec, _)) == Nil,
        )
      },
      test("literal followed by a number") {
        val codec = literal("user-") ~ SegmentCodec.int("id")
        val valid = List("user-1", "user-12", "user--5", "user-00000000012", "user-2147483647", "user--2147483648")
        val other = List("user-", "user--", "user-x", "user-abc", "user-12x", "user-2147483648", "user--2147483649")
        assertTrue(
          valid.filter(matches(codec, _)) == valid,
          other.filter(matches(codec, _)) == Nil,
        )
      },
      test("number followed by a literal") {
        val codec = SegmentCodec.long("id") ~ ".json"
        val valid = List("1.json", "-5.json", "-9223372036854775808.json")
        val other = List(".json", "-.json", "x.json", "1.jsonx", "1.jso", "1", "9223372036854775808.json")
        assertTrue(
          valid.filter(matches(codec, _)) == valid,
          other.filter(matches(codec, _)) == Nil,
        )
      },
      test("number followed by another codec") {
        val numbers = SegmentCodec.int("a") ~ "_" ~ SegmentCodec.long("b")
        val text    = SegmentCodec.int("a") ~ SegmentCodec.string("b")
        assertTrue(
          matches(numbers, "1_2"),
          !matches(numbers, "1_"),
          !matches(numbers, "1_x"),
          !matches(numbers, "1_2x"),
          matches(text, "12abc"),
          matches(text, "12"),
          !matches(text, "abc"),
          !matches(text, "2147483648abc"),
          !matches(literal("user-") ~ SegmentCodec.string("name"), "user-"),
        )
      },
    ),
    suite("hashCode")(
      test("hashCode is stable across multiple calls") {
        val codec = SegmentCodec.literal("test")
        val hash1 = codec.hashCode
        val hash2 = codec.hashCode
        assertTrue(hash1 == hash2, hash1 != 0)
      },
      test("hashCode is non-zero for all standard segment codecs") {
        val codecs: List[SegmentCodec[_]] = List(
          SegmentCodec.empty,
          SegmentCodec.literal("users"),
          SegmentCodec.int("id"),
          SegmentCodec.long("id"),
          SegmentCodec.string("name"),
          SegmentCodec.uuid("uuid"),
          SegmentCodec.trailing,
        )
        assertTrue(codecs.forall(_.hashCode != 0))
      },
    ),
  )
}
