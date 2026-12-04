/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package zio.http.codec

import java.lang.Integer.parseInt

import scala.annotation.tailrec
import scala.collection.immutable.BitSet
import scala.util.control.ControlThrowable

import zio.{Chunk, NonEmptyChunk}

/**
 * A `RichTextCodec` is a more compositional version of `TextCodec`, which has
 * similar power to traditional parser combinators / pretty printers. Although
 * slower than the simpler text codecs, they can be utilized to parse structured
 * information in HTTP headers, which in turn allows generating much better
 * error messages and documentation than otherwise possible.
 *
 * {{{
 * import zio.http.codec._
 *
 * val version: RichTextCodec[(Int, Int)] =
 *   RichTextCodec.literalUnit("v") ~> RichTextCodec.digit ~ (RichTextCodec.char('.').const('.') ~> RichTextCodec.digit)
 *
 * val decoded: Either[String, (Int, Int)] = version.decode("v1.2")   // Right((1,2))
 * val encoded: Either[String, String]     = version.encode((3, 4))   // Right(v3.4)
 * }}}
 */
sealed abstract class RichTextCodec[A] { self =>

  /** Converts a codec of `Chunk[Char]` into a codec of `String`. */
  final def string(implicit ev: A =:= Chunk[Char]): RichTextCodec[String] =
    self
      .asType[Chunk[Char]]
      .transform { c =>
        val builder = new StringBuilder(c.length)
        val iter    = c.chunkIterator
        var i       = 0
        while (iter.hasNextAt(i)) {
          builder += iter.nextAt(i)
          i += 1
        }
        builder.result()
      }(a => Chunk.fromArray(a.toCharArray))

  /**
   * Returns a new codec that is the sequential composition of this codec and
   * the specified codec, but which only produces the value of this codec.
   */
  final def <~(that: => RichTextCodec[Unit]): RichTextCodec[A] =
    self ~ that

  /**
   * Returns a new codec that is the sequential composition of this codec and
   * the specified codec, but which only produces the value of that codec.
   */
  final def ~>[B](that: => RichTextCodec[B])(implicit ev: A =:= Unit): RichTextCodec[B] =
    self.asType[Unit] ~ that

  /**
   * Returns a new codec that is the sequential composition of this codec and
   * the specified codec, producing the values of both as a tuple. The
   * [[Combiner]] flattens nested tuples and drops `Unit` values.
   */
  final def ~[B](that: => RichTextCodec[B])(implicit combiner: Combiner[A, B]): RichTextCodec[combiner.Out] =
    RichTextCodec.Zip(self, RichTextCodec.defer(that), combiner)

  /**
   * Returns a new codec that is the fallback composition of this codec and the
   * specified codec, preferring this codec, but falling back to the specified
   * codec in the event of failure.
   *
   * When both codecs have the same output type, the result type is unified (no
   * Either wrapper). When types differ, the result is Either[A, B].
   */
  final def |[B](that: => RichTextCodec[B])(implicit
    alternator: Alternator[A, B],
  ): RichTextCodec[alternator.Out] =
    RichTextCodec
      .Alt(self, RichTextCodec.defer(that))
      .transform[alternator.Out](either => either.fold(l => alternator.left(l), r => alternator.right(r)))(value =>
        alternator
          .unleft(value)
          .map(Left(_))
          .orElse(alternator.unright(value).map(Right(_)))
          .get,
      )

  /**
   * Returns a codec of `Unit` that decodes with this codec or, when it fails,
   * with `that`. It encodes `()` with this codec.
   */
  final def ~|~(that: => RichTextCodec[Unit])(implicit ev: A =:= Unit): RichTextCodec[Unit] =
    self.asType[Unit] | that

  /**
   * Transforms this constant unit codec to a constant codec of another type.
   */
  final def as[B](b: => B)(implicit ev: A =:= Unit): RichTextCodec[B] =
    self.asType[Unit].transform(_ => b)(_ => ())

  /** Returns this codec with its value type seen as `B`, which equals `A`. */
  final def asType[B](implicit ev: A =:= B): RichTextCodec[B] =
    self.asInstanceOf[RichTextCodec[B]]

  /**
   * Returns a codec that applies `pf` to each decoded value, and fails with
   * `failure` when `pf` is not defined for it. Encoding is unchanged.
   */
  final def collectOrFail(failure: String)(pf: PartialFunction[A, A]): RichTextCodec[A] = {
    val lifted = pf.lift
    transformOrFailLeft[A](lifted(_).toRight(failure))(identity)
  }

  /**
   * Decodes a value from the start of `value`, or returns an error message.
   * Text left after the decoded part is ignored: `literal("ab").decode("abc")`
   * returns `Right("ab")`.
   */
  final def decode(value: CharSequence): Either[String, A] =
    RichTextCodec.parse(value, self, new RichTextCodec.ParserIndex) match {
      case Right(a)    => Right(a)
      case Left(error) => Left(error.message)
    }

  /**
   * Constructs documentation for this rich text codec.
   */
  final def describe: Doc = Doc.p(Doc.Span.code(RichTextCodec.describe(self)))

  /**
   * Tags the codec with a label used in the documentation
   */
  final def ??(label: String): RichTextCodec.Tagged[A] = tagged(label)

  /**
   * Tags the codec with a label used in the documentation; the same as `??`.
   */
  final def tagged(label: String): RichTextCodec.Tagged[A] = RichTextCodec.Tagged(label, self)

  /**
   * Tags the codec with a label used in the documentation. The label will be
   * used but not explained
   */
  final def ?!(label: String): RichTextCodec.Tagged[A] = taggedUnexplained(label)

  /**
   * Tags the codec with a label used, but not explained, in the documentation;
   * the same as `?!`.
   */
  final def taggedUnexplained(label: String): RichTextCodec.Tagged[A] =
    RichTextCodec.Tagged(label, self, descriptionNotNeeded = true)

  /**
   * Encodes a value into a string, or if this is not possible, fails with an
   * error message.
   */
  final def encode(value: A): Either[String, String] = RichTextCodec.encode(value, self)

  /**
   * Converts a codec of `Either[B, B]` into a codec of `B`. Decoding returns
   * the value of either side; encoding uses the right side.
   */
  final def merge[B](implicit ev: A <:< Either[B, B]): RichTextCodec[B] = {
    val codec = self.asInstanceOf[RichTextCodec[Either[B, B]]]
    codec.transform[B](_.merge)(Right(_))
  }

  /**
   * Returns a codec of `Option[A]` that decodes like this codec and wraps the
   * value in `Some`; it fails when this codec fails, and does not return
   * `None`. It encodes `None` as `default`.
   */
  final def optional(default: A): RichTextCodec[Option[A]] =
    self.transform[Option[A]](a => Some(a))(_.fold(default)(identity))

  /**
   * A codec that decodes this codec zero or more times, as long as it succeeds.
   */
  final lazy val repeat: RichTextCodec[Chunk[A]] =
    RichTextCodec.Repeated(self)

  /**
   * Like `repeat`, but fails with `Expected at least one element` when this
   * codec decodes nothing.
   */
  final lazy val repeatNonEmpty: RichTextCodec[NonEmptyChunk[A]] =
    self.repeat.transformOrFailLeft[NonEmptyChunk[A]](chunk =>
      if (chunk.isEmpty) Left("Expected at least one element")
      else Right(NonEmptyChunk.fromIterable(chunk.head, chunk.tail)),
    )(chunk => chunk.toChunk)

  /**
   * Returns a codec of a one-element `NonEmptyChunk`; encoding uses the first
   * element.
   */
  final def singleton: RichTextCodec[NonEmptyChunk[A]] =
    self.transform(a => NonEmptyChunk.single(a))(_.head)

  /**
   * Transforms the value type of this codec with `f` when decoding and `g` when
   * encoding.
   */
  final def transform[B](f: A => B)(g: B => A): RichTextCodec[B] =
    self.transformOrFail[B](a => Right(f(a)))(b => Right(g(b)))

  /**
   * Transforms the value type of this codec with `f` when decoding and `g` when
   * encoding; a `Left` is the error message.
   */
  final def transformOrFail[B](f: A => Either[String, B])(g: B => Either[String, A]): RichTextCodec[B] =
    RichTextCodec.TransformOrFail(self, f, g)

  /** Like `transformOrFail`, but only decoding (`f`) can fail. */
  final def transformOrFailLeft[B](f: A => Either[String, B])(g: B => A): RichTextCodec[B] =
    self.transformOrFail[B](f)(b => Right(g(b)))

  /** Like `transformOrFail`, but only encoding (`g`) can fail. */
  final def transformOrFailRight[B](f: A => B)(g: B => Either[String, A]): RichTextCodec[B] =
    self.transformOrFail[B](a => Right(f(a)))(g)

  /**
   * Converts this codec of `A` into a codec of `Unit` by specifying a canonical
   * value to use when an HTTP client needs to generate a value for this codec.
   */
  final def const(canonical: A): RichTextCodec[Unit] =
    self.transform[Unit](_ => ())(_ => canonical)

  /**
   * Attempts to validate a decoded value, or fails using the specified failure
   * message.
   */
  final def validate(failure: String)(p: A => Boolean): RichTextCodec[A] =
    collectOrFail(failure) {
      case x if p(x) => x
    }

  /**
   * Returns a codec that adds `errorMessage` to the error when decoding fails.
   * The error then holds both messages in parentheses, the error of this codec
   * first and `errorMessage` second.
   */
  final def withError(errorMessage: String): RichTextCodec[A] =
    self | RichTextCodec.fail[A](errorMessage)

}

/** Constructors of [[RichTextCodec]] values. */
object RichTextCodec {
  private[codec] case object Empty                                                    extends RichTextCodec[Unit]
  private[codec] final case class CharIn(set: BitSet)                                 extends RichTextCodec[Char] {
    // Rendering the description is expensive, and only a failed parse needs it
    lazy val errorMessage: Left[String, Nothing] =
      Left(s"Expected, but did not find: ${this.describe}")

    private[codec] val notFound: Left[ParseError, Nothing] = Left(new ParseError.CharNotFound(this))
  }
  private[codec] final case class Repeated[A](codec: RichTextCodec[A])                extends RichTextCodec[Chunk[A]]
  private[codec] final case class TransformOrFail[A, B](
    codec: RichTextCodec[A],
    to: A => Either[String, B],
    from: B => Either[String, A],
  ) extends RichTextCodec[B]
  private[codec] final case class Alt[A, B](left: RichTextCodec[A], right: RichTextCodec[B])
      extends RichTextCodec[Either[A, B]]
  private[codec] final case class Lazy[A](private val codec0: () => RichTextCodec[A]) extends RichTextCodec[A]    {
    lazy val codec: RichTextCodec[A] = codec0()
  }

  /**
   * The extractor of lazy codecs, which returns the codec without the function
   * that creates it.
   */
  object Lazy {
    // Prevents us from accidentally extracting the codec function in pattern matching. However, compiling doesn't work
    // with Scala 2.12 when used this way so it's only defined just to be safe
    /** Returns the codec of `l`, created on first use. */
    def unapply[A](l: Lazy[A]): Option[RichTextCodec[A]] = Some(l.codec)
  }

  private[codec] final case class Zip[A, B, C](
    left: RichTextCodec[A],
    right: RichTextCodec[B],
    combiner: Combiner.WithOut[A, B, C],
  ) extends RichTextCodec[C]

  private[codec] final case class Tagged[A](
    name: String,
    codec: RichTextCodec[A],
    descriptionNotNeeded: Boolean = false,
  ) extends RichTextCodec[A]

  /**
   * Returns a lazy codec, which can be used to define recursive codecs.
   */
  def defer[A](codec: => RichTextCodec[A]): RichTextCodec[A] =
    Lazy(() => codec)

  /**
   * A codec that describes a single specified character.
   */
  def char(c: Char): RichTextCodec[Char] = CharIn(BitSet(c.toInt))

  /** A codec that describes a single character that is one of `cs`. */
  def chars(cs: Char*): RichTextCodec[Char] =
    CharIn(BitSet(cs.map(_.toInt): _*))

  /** A codec that describes a single character that is not one of `cs`. */
  def charsNot(cs: Char*): RichTextCodec[Char] = {
    // every char, then without `cs`: testing each of the 65,536 chars against `cs` is slow
    val words = Array.fill(CharWords)(-1L)
    cs.foreach(c => words(c >> 6) &= ~(1L << c.toInt))
    CharIn(BitSet.fromBitMaskNoCopy(words))
  }

  /**
   * A codec that describes a digit character.
   */
  val digit: RichTextCodec[Int] =
    filter(c => c >= '0' && c <= '9').transform(c => parseInt(c.toString))(x => x.toString.head)

  /**
   * A codec that describes nothing at all. Such codecs successfully decode even
   * on empty input, and when encoded, do not produce any text output.
   */
  val empty: RichTextCodec[Unit] = Empty

  /**
   * A codec that always fails with `message`, when decoding and when encoding.
   */
  def fail[A](message: String): RichTextCodec[A] =
    empty.transformOrFail(_ => Left(message))(_ => Left(message))

  /**
   * Defines a new codec for a single character based on the specified
   * predicate.
   */
  def filter(pred: Char => Boolean): RichTextCodec[Char] = {
    // a plain loop: going through a `Char` range boxes each of its 65,536 chars
    val words = new Array[Long](CharWords)
    var c     = 0
    while (c <= Char.MaxValue) {
      if (pred(c.toChar)) words(c >> 6) |= 1L << c
      c += 1
    }
    CharIn(BitSet.fromBitMaskNoCopy(words))
  }

  // the number of 64-bit words in a bit mask with one bit for each of the 65,536 chars. A literal, so it's a constant
  // even for `digit` and `letter`, which are initialized before it
  private final val CharWords = 1024

  /**
   * A codec for a single character that satisfies `pred`. When the character
   * does not satisfy `pred`, the error is the one of `filter`, and `failure` is
   * not used.
   */
  def filterOrFail(pred: Char => Boolean)(failure: String): RichTextCodec[Char] =
    filter(pred).collectOrFail(failure) { case c => c }

  /**
   * A codec that describes a letter character.
   */
  val letter: RichTextCodec[Char] = filter(_.isLetter) ?! "letter"

  /**
   * A codec that describes zero or more letters as a `String`. Decoding stops
   * at the first character that is not a letter.
   */
  val string: RichTextCodec[String] = letter.repeat.string

  /**
   * A codec that describes a literal character sequence.
   */
  def literal(lit: String): RichTextCodec[String] =
    literalUnit(lit).as(lit)

  /** A codec that describes a literal character sequence, as `Unit`. */
  def literalUnit(lit: String): RichTextCodec[Unit] = {
    def loop(list: List[Char]): RichTextCodec[Unit] =
      list match {
        case head :: tail =>
          char(head).const(head) ~> loop(tail)
        case Nil          => empty
      }

    loop(lit.toList)
  }

  /**
   * A codec that describes a literal character sequence, ignoring case.
   */
  def literalCI(lit: String): RichTextCodec[String] = {
    def loop(list: List[Char]): RichTextCodec[Unit] =
      list match {
        case head :: tail =>
          CharIn(BitSet(head.toUpper.toInt, head.toLower.toInt)).const(head) ~> loop(tail)
        case Nil          => empty
      }

    loop(lit.toList).as(lit)
  }

  /**
   * A codec that describes any number of whitespace characters.
   */
  lazy val whitespaces: RichTextCodec[Unit] =
    whitespaceChar.repeat.transform(_ => ())(_ => Chunk.empty)

  /**
   * A codec that describes a single whitespace character.
   */
  lazy val whitespaceChar: RichTextCodec[Unit] = filter(_.isWhitespace).const(' ')

  private def describe[A](codec: RichTextCodec[A]): String = {

    sealed trait DocPart
    object DocPart {

      private val escapedChars: Map[Char, String] =
        "“”[]\\\"".map(c => c -> s"\\$c").toMap ++ Map(
          '\t' -> "\\t",
          '\b' -> "\\b",
          '\r' -> "\\r",
          '\n' -> "\\n",
          '\f' -> "\\f",
        )

      object Empty                                       extends DocPart {
        override def toString: String = "«empty»"
      }
      final case class Literal(ranges: List[CharRanges]) extends DocPart {
        override def toString: String = s"“${ranges.mkString}”"
      }
      final case class Repeated(it: DocPart)             extends DocPart {
        override def toString: String = s"“$it”*"
      }

      final case class CharRange(from: Char, to: Char) extends DocPart {
        override def toString: String = if (from == to) escapedChars.getOrElse(from, from.toString)
        else if (from + 1 == to)
          s"${escapedChars.getOrElse(from, from.toString)}${escapedChars.getOrElse(to, to.toString)}"
        else s"${escapedChars.getOrElse(from, from.toString)}-${escapedChars.getOrElse(to, to.toString)}"
      }

      final case class CharRanges(ranges: List[CharRange]) extends DocPart {
        override def toString: String = ranges match {
          case CharRange(from, to) :: Nil if from == to => escapedChars.getOrElse(from, from.toString)
          case _                                        => s"[${ranges.map(_.toString).mkString}]"
        }
      }

      final case class Ref(name: String)              extends DocPart {
        override def toString: String = s"«$name»"
      }
      final case class Sequence(parts: List[DocPart]) extends DocPart {

        override def toString: String =
          parts.map {
            case a: Alternatives => s"($a)"
            case p               => p.toString
          }.mkString(" ")

      }
      final case class Alternatives(parts: List[DocPart])    extends DocPart {
        override def toString: String = parts.map(_.toString).mkString(" | ")
      }
      final case class Optional(it: DocPart)                 extends DocPart {
        override def toString: String =
          it match {
            case _: Alternatives | _: Sequence => s"($it)?"
            case _                             => s"$it?"
          }
      }
      final case class Defintion(name: String, doc: DocPart) extends DocPart {
        override def toString: String = s"«$name» ⩴ $doc"
      }
    }

    // Identifies cycles and names the anonymous cyclic ones
    def findCycles(
      seen: Set[RichTextCodec[_]],
      lastAnonymous: Int,
      tags: Map[RichTextCodec[_], Tagged[_]],
      codec: RichTextCodec[_],
    ): (Map[RichTextCodec[_], Tagged[_]], Int) = {
      if (seen(codec)) {
        (codec, tags.get(codec)) match {
          case (_, Some(_))            => (tags, lastAnonymous)
          case (Tagged(_, _, _), None) => (tags, lastAnonymous)
          case (_, None)               => (Map(codec -> Tagged(s"${lastAnonymous + 1}", codec)), lastAnonymous + 1)
        }
      } else
        codec match {
          case Empty | CharIn(_)        => (tags, lastAnonymous)
          case TransformOrFail(c, _, _) =>
            val res = findCycles(seen + codec, lastAnonymous, tags, c)
            (res._1 ++ res._1.get(c).map(t => codec -> t), res._2)
          case Alt(left, right)         =>
            val lc = findCycles(seen + codec, lastAnonymous, tags, left)
            findCycles(seen + codec, lc._2, tags ++ lc._1, right)
          case l: Lazy[A @unchecked]    =>
            val res = findCycles(seen + codec, lastAnonymous, tags, l.codec)
            (res._1 ++ res._1.get(l.codec).map(t => codec -> t), res._2)
          case Zip(left, right, _)      =>
            val lc = findCycles(seen + codec, lastAnonymous, tags, left)
            findCycles(seen + codec, lc._2, tags ++ lc._1, right)
          case Repeated(codec0)         =>
            val res = findCycles(seen + codec, lastAnonymous, tags, codec0)
            (res._1 ++ res._1.get(codec0).map(t => codec -> t), res._2)
          case t @ Tagged(_, c, _)      =>
            @tailrec def addTag(
              tags: Map[RichTextCodec[_], Tagged[_]],
              c: RichTextCodec[_],
            ): Map[RichTextCodec[_], Tagged[_]] =
              c match {
                case l: Lazy[A @unchecked]        => addTag(tags + (c -> t), l.codec)
                case TransformOrFail(codec, _, _) => addTag(tags + (c -> t), codec)
                case _                            => tags + (c -> t)
              }
            findCycles(seen + codec, lastAnonymous, addTag(tags, c), c)
        }
    }

    val (cycles, _) = findCycles(Set.empty, 0, Map.empty, codec)
    final case class PartialDescription(
      description: DocPart,
      taggedToDescribe: List[Tagged[_]] = Nil,
    )

    def explain(tagged: Tagged[_], namesSeen: Set[String]): PartialDescription = {
      val pd = loop(tagged.codec, namesSeen + tagged.name, tagged)
      pd.copy(description = DocPart.Defintion(tagged.name, pd.description))
    }

    def loop(
      codec: RichTextCodec[_],
      namesSeen: Set[String],
      explaining: RichTextCodec[_],
      seen: Boolean = false,
    ): PartialDescription = {

      cycles.get(codec) match {
        case Some(tagged) if explaining != tagged || seen => loop(tagged, namesSeen, explaining, seen)
        case _                                            =>
          codec match {
            case Empty       => PartialDescription(DocPart.Empty)
            case CharIn(set) =>
              val firstChunk = if (set('-')) Chunk[(Int, Int)](('-', '-')) else Chunk.empty[(Int, Int)]
              val tuple      = set.filterNot(_ == '-').foldLeft((firstChunk, (-1, -1))) { case ((acc, (min, max)), c) =>
                if (min == -1) (acc, (c, c))
                else if (c == max + 1) (acc, (min, c))
                else (acc :+ ((min, max)), (c, c))
              }

              val finalElement = if (tuple._2 == ((-1, -1))) Chunk.empty else Chunk.single(tuple._2)

              val chunk: Chunk[DocPart.CharRange] = (tuple._1 ++ finalElement).map { case (min, max) =>
                DocPart.CharRange(min.toChar, max.toChar)
              }
              PartialDescription(
                DocPart.CharRanges(
                  chunk.toList,
                ),
              )

            case Alt(left, right)                                    =>
              val leftDescription  = loop(left, namesSeen, explaining, cycles.contains(left))
              val rightDescription =
                loop(
                  right,
                  namesSeen ++ leftDescription.taggedToDescribe.map(_.name),
                  explaining,
                  cycles.contains(right),
                )
              PartialDescription(
                (leftDescription.description, rightDescription.description) match {
                  case (DocPart.Empty, DocPart.Empty)                   => DocPart.Empty
                  case (DocPart.Empty, r @ DocPart.Optional(_))         => r
                  case (l @ DocPart.Optional(_), DocPart.Empty)         => l
                  case (DocPart.Empty, r: DocPart.CharRanges)           => DocPart.Optional(DocPart.Literal(List(r)))
                  case (DocPart.Empty, r)                               => DocPart.Optional(r)
                  case (l: DocPart.CharRanges, DocPart.Empty)           => DocPart.Optional(DocPart.Literal(List(l)))
                  case (DocPart.CharRanges(lr), DocPart.CharRanges(rr)) => DocPart.CharRanges(lr ++ rr)
                  case (l: DocPart.CharRanges, r) => DocPart.Alternatives(List(DocPart.Literal(List(l)), r))
                  case (l, r: DocPart.CharRanges) => DocPart.Alternatives(List(l, DocPart.Literal(List(r))))
                  case (l, DocPart.Empty)         => DocPart.Optional(l)
                  case (DocPart.Alternatives(la), DocPart.Alternatives(ra)) => DocPart.Alternatives(la ++ ra)
                  case (DocPart.Alternatives(la), r)                        => DocPart.Alternatives(la :+ r)
                  case (l, DocPart.Alternatives(ra))                        => DocPart.Alternatives(l :: ra)
                  case (l, r)                                               => DocPart.Alternatives(List(l, r))
                },
                leftDescription.taggedToDescribe ++ rightDescription.taggedToDescribe,
              )
            case l: Lazy[A @unchecked]                               =>
              loop(l.codec, namesSeen, explaining, seen)
            case Repeated(codec0)                                    =>
              val c       = cycles.getOrElse(codec0, codec0)
              val partial = loop(codec0, namesSeen, explaining, cycles.contains(c))
              PartialDescription(DocPart.Repeated(partial.description), partial.taggedToDescribe)
            case Zip(left, right, _)                                 =>
              val l                = cycles.getOrElse(left, left)
              val r                = cycles.getOrElse(right, right)
              val leftDescription  = loop(l, namesSeen, explaining, cycles.contains(l))
              val rightDescription =
                loop(r, namesSeen ++ leftDescription.taggedToDescribe.map(_.name), explaining, cycles.contains(r))
              val d                =
                (leftDescription.description, rightDescription.description) match {
                  case (DocPart.Empty, rs)                              => rs
                  case (ls, DocPart.Empty)                              => ls
                  case (DocPart.Literal(lt), DocPart.Literal(rt))       => DocPart.Literal(lt ++ rt)
                  case (lr: DocPart.CharRanges, rr: DocPart.CharRanges) => DocPart.Literal(List(lr, rr))
                  case (DocPart.Literal(lt), rr: DocPart.CharRanges)    => DocPart.Literal(lt :+ rr)
                  case (lr: DocPart.CharRanges, DocPart.Literal(rt))    => DocPart.Literal(lr :: rt)
                  case (lr: DocPart.CharRanges, rs) => DocPart.Sequence(List(DocPart.Literal(List(lr)), rs))
                  case (ls, rr: DocPart.CharRanges) => DocPart.Sequence(List(ls, DocPart.Literal(List(rr))))
                  case (DocPart.Sequence(lps), DocPart.Sequence(rps)) => DocPart.Sequence(lps ++ rps)
                  case (DocPart.Sequence(lps), rs)                    => DocPart.Sequence(lps :+ rs)
                  case (ls, DocPart.Sequence(rps))                    => DocPart.Sequence(ls :: rps)
                  case (ls, rs)                                       => DocPart.Sequence(List(ls, rs))

                }
              PartialDescription(d, leftDescription.taggedToDescribe ++ rightDescription.taggedToDescribe)
            case TransformOrFail(c, _, _)                            => loop(c, namesSeen, explaining, seen)
            case t @ Tagged(_, c, false) if explaining == t && !seen =>
              loop(c, namesSeen, explaining, seen = true)
            case t @ Tagged(name, _, false) if !namesSeen(name)      => PartialDescription(DocPart.Ref(name), List(t))
            case Tagged(name, _, _)                                  => PartialDescription(DocPart.Ref(name))
          }
      }
    }

    @tailrec
    def getLines(
      linesRev: List[String],
      codecsToDescribe: List[RichTextCodec[_]],
      namesSeen: Set[String],
    ): List[String] = {
      codecsToDescribe match {
        case Nil       => linesRev
        case h :: tail =>
          val (partialDescription, thisName) = h match {
            case t @ Tagged(_, _, false) => (explain(t, namesSeen), Set(t.name))
            case c                       => (loop(c, namesSeen, Empty), Set.empty[String])
          }
          val line                           = (partialDescription.description match {
            case d: DocPart.CharRanges => DocPart.Literal(List(d))
            case d                     => d
          }).toString

          val stillToDescribe = tail ++ partialDescription.taggedToDescribe
          val namesSeenNow    = namesSeen ++ partialDescription.taggedToDescribe.map(_.name) ++ thisName

          getLines(line :: linesRev, stillToDescribe, namesSeenNow)
      }
    }

    getLines(Nil, List(cycles.getOrElse(codec, codec)), Set.empty).reverse.mkString("\n")
  }

  private case class EncodingError(error: String) extends ControlThrowable

  private def encode[A](value: A, self: RichTextCodec[A]): Either[String, String] = {
    val builder = new StringBuilder()

    def loop[AA](value: AA, self: RichTextCodec[AA]): Unit = {
      self match {
        case RichTextCodec.CharIn(_)                       =>
          builder append value.asInstanceOf[Char]
          ()
        case RichTextCodec.TransformOrFail(codec, _, from) =>
          from(value) match {
            case Right(value2) => loop(value2, codec)
            case Left(err)     => throw EncodingError(err)
          }
        case RichTextCodec.Zip(left, right, combiner)      =>
          val (a, b) = combiner.separate(value)
          loop(a, left)
          loop(b, right)
        case RichTextCodec.Alt(left, right)                =>
          value match {
            case Left(a)  => loop(a, left)
            case Right(b) => loop(b, right)
          }
        case l: RichTextCodec.Lazy[AA]                     => loop(value, l.codec)
        case RichTextCodec.Tagged(_, codec, _)             => loop(value, codec)
        case RichTextCodec.Empty                           => ()
        case RichTextCodec.Repeated(codec)                 =>
          val iter = value.chunkIterator
          var i    = 0
          while (iter.hasNextAt(i)) {
            loop(iter.nextAt(i), codec)
            i += 1
          }
          ()
      }
    }

    try {
      loop(value, self)
      Right(builder.result())
    } catch {
      case EncodingError(error) => Left(error)
    }
  }

  // A failure to parse, which is only rendered as a message when `decode` returns it: most failures, such as the one
  // that ends a repetition or the left side of an alternative that the right side parses, are discarded
  private[codec] sealed trait ParseError {
    def message: String
  }

  private[codec] object ParseError {
    final class CharNotFound(codec: CharIn) extends ParseError {
      def message: String = codec.errorMessage.value
    }

    final case class Failed(message: String) extends ParseError

    final class BothFailed(left: ParseError, right: ParseError) extends ParseError {
      def message: String = s"(${left.message}, ${right.message})"
    }
  }

  private def parse[A](value: CharSequence, self: RichTextCodec[A], parserIdx: ParserIndex): Either[ParseError, A] = {
    self match {
      case self @ CharIn(bitset) =>
        val idx = parserIdx.getAndIncr()
        if (value.length <= idx || !bitset.contains(value.charAt(idx).toInt)) {
          parserIdx.decr()
          self.notFound
        } else {
          Right(value.charAt(idx))
        }

      case TransformOrFail(codec, to, _) =>
        parse(value, codec, parserIdx) match {
          case Right(a)       =>
            to(a) match {
              case Right(b)      => Right(b)
              case Left(message) => Left(ParseError.Failed(message))
            }
          case left @ Left(_) => left.asInstanceOf[Either[ParseError, A]]
        }

      case RichTextCodec.Zip(left, right, combiner) =>
        for {
          l <- parse(value, left, parserIdx)
          r <- parse(value, right, parserIdx)
        } yield combiner.combine(l, r)

      case Alt(left, right) =>
        val startIdx = parserIdx.get()
        parse(value, left, parserIdx) match {
          case Right(a)        => Right(Left(a))
          case Left(errorLeft) =>
            parserIdx.set(startIdx)
            parse(value, right, parserIdx) match {
              case Right(b)         => Right(Right(b))
              case Left(errorRight) =>
                parserIdx.set(startIdx)
                Left(new ParseError.BothFailed(errorLeft, errorRight))
            }
        }

      case l: RichTextCodec.Lazy[A] => parse(value, l.codec, parserIdx)

      case RichTextCodec.Tagged(_, codec, _) => parse(value, codec, parserIdx)

      case Empty => Right(())

      case RichTextCodec.Repeated(codec) =>
        singleChars(codec) match {
          case Some(bitset) => parseChars(value, bitset, parserIdx)
          case None         =>
            val builder            = Chunk.newBuilder[Any]
            @tailrec
            def loop(): Chunk[Any] =
              parse(value, codec, parserIdx) match {
                case Right(v) => builder += v; loop()
                case _        => builder.result()
              }
            Right(loop().asInstanceOf[A])
        }
    }
  }

  private def singleChars(codec: RichTextCodec[_]): Option[BitSet] =
    codec match {
      case CharIn(bitset)               => Some(bitset)
      case Tagged(_, CharIn(bitset), _) => Some(bitset)
      case _                            => None
    }

  // A repetition of single chars, without parsing each one: the char that ends it would build an error message
  private def parseChars[A](value: CharSequence, bitset: BitSet, parserIdx: ParserIndex): Either[ParseError, A] = {
    val start = parserIdx.get()
    var end   = start
    while (end < value.length && bitset.contains(value.charAt(end).toInt)) end += 1
    parserIdx.set(end)
    Right(Chunk.fromArray(value.subSequence(start, end).toString.toCharArray).asInstanceOf[A])
  }

  private class ParserIndex {
    private var i = 0

    def get(): Int          = i
    def set(idx: Int): Unit = i = idx

    def getAndIncr(): Int = {
      val res = i
      i += 1
      res
    }

    def decr(): Unit = i -= 1
  }

}
