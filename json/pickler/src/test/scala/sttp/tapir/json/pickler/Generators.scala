package sttp.tapir.json.pickler

import org.scalacheck.{Arbitrary, Gen}
import sttp.tapir.{FieldName, ValidationResult}
import sttp.tapir.DecodeResult.Error.JsonError

import java.time.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import scala.deriving.Mirror

/** ScalaCheck generators for the fixtures, shared by `SchemaCodecAgreementTest` and `DifferentialOracleTest`.
  *
  * Strings mix plain ASCII with characters that need escaping and non-BMP code points, so that both suites exercise the writer's escaping
  * paths; numbers cover the full range of each type.
  */
/** Fixtures that exist only for the property-based suites. */
object PropertyFixtures {
  case class ErrorCodeHolder(fieldA: Fixtures.ErrorCode, fieldB: String)
  case class TimeLeaves(
      instant: Instant,
      date: LocalDate,
      dateTime: LocalDateTime,
      offsetDateTime: OffsetDateTime,
      zonedDateTime: ZonedDateTime,
      duration: Duration,
      uuid: UUID
  )
  case class Wide(
      f1: Int,
      f2: Int,
      f3: Int,
      f4: Int,
      f5: Int,
      f6: Int,
      f7: Int,
      f8: Int,
      f9: Int,
      f10: Int,
      f11: Int,
      f12: Int,
      f13: Int,
      f14: Int,
      f15: Int,
      f16: Int,
      f17: Int,
      f18: Int,
      f19: Int,
      f20: Int,
      f21: Int,
      f22: Int,
      f23: Int,
      f24: Int
  )
  case class MultipleParameterLists(a: Int)(val b: String)
  case class WithJavaEnums(day: DayOfWeek, unit: TimeUnit)
  case class Numbers(
      b: Byte,
      s: Short,
      i: Int,
      l: Long,
      f: Float,
      d: Double,
      bd: BigDecimal,
      bi: BigInt,
      jbd: java.math.BigDecimal,
      jbi: java.math.BigInteger
  )
  case class ArrayHolder(ints: Array[Int], bytes: Array[Byte], items: Array[Fixtures.FlatClass])
  case class GenericBox[A](value: A, values: List[A])
  sealed trait Opt[+A]
  case class Present[A](value: A) extends Opt[A]
  case object Absent extends Opt[Nothing]
}

object Generators {
  import Fixtures.*
  import CodecFixtures.{Edge, MutualA, MutualB, Node, SimpleNode, Tree}
  import PropertyFixtures.*

  val genString: Gen[String] = Gen.frequency(
    5 -> Gen.alphaNumStr,
    2 -> Gen.asciiPrintableStr,
    1 -> Gen.oneOf("zażółć", "日本語", "😀 emoji", "tab\tnewline\n", "quote\"backslash\\", "\u0001control", ""),
    1 -> Arbitrary.arbString.arbitrary // not `arbitrary[String]`: that would be the (lazy) given below, i.e. this very generator
  )

  given Arbitrary[String] = Arbitrary(genString)

  given Arbitrary[UUID] = Arbitrary(Gen.uuid)

  // Years 1900-2100, so that every value is within RFC 3339's four-digit years; some on whole minutes, which `toString` writes without seconds.
  private val genInstant: Gen[Instant] = for {
    seconds <- Gen.choose(-2208988800L, 4102444800L)
    wholeMinute <- Arbitrary.arbitrary[Boolean]
    nanos <- if (wholeMinute) Gen.const(0) else Gen.choose(0, 999999999)
  } yield Instant.ofEpochSecond(if (wholeMinute) seconds / 60 * 60 else seconds, nanos)
  private val genOffset: Gen[ZoneOffset] = Gen.choose(-72, 72).map(quarters => ZoneOffset.ofTotalSeconds(quarters * 900))

  given Arbitrary[TimeLeaves] = Arbitrary(
    for {
      instant <- genInstant
      offset <- genOffset
      duration <- Gen.zip(Gen.choose(-1000000000L, 1000000000L), Gen.choose(0, 999999999))
      uuid <- Gen.uuid
    } yield {
      val dateTime = instant.atOffset(offset)
      TimeLeaves(
        instant,
        dateTime.toLocalDate,
        dateTime.toLocalDateTime,
        dateTime,
        dateTime.toZonedDateTime,
        Duration.ofSeconds(duration._1, duration._2),
        uuid
      )
    }
  )
  given Arbitrary[Wide] = Arbitrary(
    Gen.listOfN(24, Arbitrary.arbitrary[Int]).map(fs => summon[Mirror.ProductOf[Wide]].fromProduct(Tuple.fromArray(fs.toArray[Any])))
  )
  given Arbitrary[MultipleParameterLists] = Arbitrary(
    for (a <- Arbitrary.arbitrary[Int]; b <- genString) yield MultipleParameterLists(a)(b)
  )
  given Arbitrary[WithJavaEnums] = Arbitrary(
    for (day <- Gen.oneOf(DayOfWeek.values.toSeq); unit <- Gen.oneOf(TimeUnit.values.toSeq)) yield WithJavaEnums(day, unit)
  )
  given Arbitrary[Opt[Int]] = Arbitrary(Gen.oneOf(Gen.const(Absent), Arbitrary.arbitrary[Int].map(Present(_))))
  given Arbitrary[ValidationResult] = Arbitrary(
    Gen.oneOf(Gen.const(ValidationResult.Valid), Gen.listOf(genString).map(ValidationResult.Invalid(_)))
  )
  given Arbitrary[JsonError] = Arbitrary(
    for (msg <- genString; path <- Gen.listOf(Gen.zip(genString, genString).map(FieldName(_, _)))) yield JsonError(msg, path)
  )

  given Arbitrary[FlatClass] = Arbitrary(for (a <- Arbitrary.arbitrary[Int]; b <- genString) yield FlatClass(a, b))
  given Arbitrary[InnerClass] = Arbitrary(Arbitrary.arbitrary[Int].map(InnerClass(_)))
  given Arbitrary[TopClass] = Arbitrary(for (a <- genString; b <- Arbitrary.arbitrary[InnerClass]) yield TopClass(a, b))
  given Arbitrary[AnnotatedInnerClass] = Arbitrary(for (a <- genString; b <- genString) yield AnnotatedInnerClass(a, b))
  given Arbitrary[TopClass2] = Arbitrary(for (a <- genString; b <- Arbitrary.arbitrary[AnnotatedInnerClass]) yield TopClass2(a, b))
  given Arbitrary[FlatClassWithOption] = Arbitrary(
    for (a <- genString; b <- Gen.option(Arbitrary.arbitrary[Int]); c <- Arbitrary.arbitrary[Boolean]) yield FlatClassWithOption(a, b, c)
  )
  given Arbitrary[NestedClassWithOption] = Arbitrary(Gen.option(Arbitrary.arbitrary[FlatClassWithOption]).map(NestedClassWithOption(_)))
  given Arbitrary[FlatClassWithList] = Arbitrary(
    for (a <- genString; b <- Gen.listOf(Arbitrary.arbitrary[Int])) yield FlatClassWithList(a, b)
  )
  given Arbitrary[NestedClassWithList] = Arbitrary(Gen.listOf(Arbitrary.arbitrary[FlatClassWithList]).map(NestedClassWithList(_)))
  given Arbitrary[SimpleTestResult] = Arbitrary(genString.map(SimpleTestResult(_)))
  given Arbitrary[ClassWithMap] = Arbitrary(Gen.mapOf(Gen.zip(Gen.alphaNumStr, Arbitrary.arbitrary[SimpleTestResult])).map(ClassWithMap(_)))
  given Arbitrary[ClassWithEither] = Arbitrary(
    for (a <- genString; b <- Gen.either(genString, Arbitrary.arbitrary[SimpleTestResult])) yield ClassWithEither(a, b)
  )
  given Arbitrary[ClassWithValues] = Arbitrary(
    for (id <- Gen.uuid; name <- genString; age <- Arbitrary.arbitrary[Int]) yield ClassWithValues(UserId(id), UserName(name), age)
  )
  given Arbitrary[CodecFixtures.ClassWithSomeDefault] = Arbitrary(
    for (c <- Gen.option(Arbitrary.arbitrary[Int]); n <- Gen.option(genString); id <- Arbitrary.arbitrary[Int])
      yield CodecFixtures.ClassWithSomeDefault(c, n, id)
  )
  given Arbitrary[ClassWithScalaDefault] = Arbitrary(for (a <- genString; b <- genString) yield ClassWithScalaDefault(a, b))

  given Arbitrary[ErrorCode] = Arbitrary(
    Gen.oneOf(Gen.const(ErrorNotFound), Gen.const(ErrorTimeout), genString.map(CustomError(_)))
  )
  given Arbitrary[ErrorCodeHolder] = Arbitrary(for (a <- Arbitrary.arbitrary[ErrorCode]; b <- genString) yield ErrorCodeHolder(a, b))
  given Arbitrary[Status] = Arbitrary(
    Gen.oneOf(Arbitrary.arbitrary[Int].map(StatusOk(_)), Arbitrary.arbitrary[Int].map(StatusBadRequest(_)), Gen.const(StatusInternalError))
  )
  given Arbitrary[StatusResponse] = Arbitrary(Arbitrary.arbitrary[Status].map(StatusResponse(_)))
  given Arbitrary[SealedVariant] = Arbitrary(Gen.oneOf(VariantA, VariantB, VariantC))
  given Arbitrary[SealedVariantContainer] = Arbitrary(Arbitrary.arbitrary[SealedVariant].map(SealedVariantContainer(_)))
  given Arbitrary[NotAllSealedVariant] = Arbitrary(
    Gen.oneOf(Gen.const(NotAllSealedVariantA), Arbitrary.arbitrary[Int].map(NotAllSealedVariantB(_)))
  )
  given Arbitrary[ColorEnum] = Arbitrary(Gen.oneOf(ColorEnum.values.toSeq))
  given Arbitrary[Response] = Arbitrary(for (c <- Arbitrary.arbitrary[ColorEnum]; d <- genString) yield Response(c, d))
  given Arbitrary[RichColorEnum] = Arbitrary(Gen.oneOf(RichColorEnum.values.toSeq))
  given Arbitrary[RichColorResponse] = Arbitrary(Arbitrary.arbitrary[RichColorEnum].map(RichColorResponse(_)))
  given Arbitrary[Entity] = Arbitrary(
    Gen.oneOf(
      for (f <- genString; a <- Arbitrary.arbitrary[Int]) yield Entity.Person(f, a),
      genString.map(Entity.Business(_))
    )
  )

  given Arbitrary[Tree] = Arbitrary(Gen.sized { size =>
    def tree(depth: Int): Gen[Tree] =
      for {
        value <- Arbitrary.arbitrary[Int]
        children <- if (depth <= 0) Gen.const(Nil) else Gen.resize(size / 2, Gen.listOf(Gen.lzy(tree(depth - 1))))
      } yield Tree(value, children)
    tree(3)
  })

  given Arbitrary[Node] = Arbitrary {
    def node(depth: Int): Gen[Node] =
      if (depth <= 0) Arbitrary.arbitrary[Long].map(SimpleNode(_))
      else
        Gen.oneOf(
          Arbitrary.arbitrary[Long].map(SimpleNode(_)),
          for (id <- Arbitrary.arbitrary[Long]; s <- Gen.lzy(node(depth - 1))) yield Edge(id, s)
        )
    node(4)
  }

  given Arbitrary[MutualA] = Arbitrary {
    def a(depth: Int): Gen[MutualA] =
      for (id <- Arbitrary.arbitrary[Int]; b <- if (depth <= 0) Gen.const(None) else Gen.option(Gen.lzy(b(depth - 1)))) yield MutualA(b, id)
    def b(depth: Int): Gen[MutualB] =
      for (id <- Arbitrary.arbitrary[Int]; a0 <- if (depth <= 0) Gen.const(None) else Gen.option(Gen.lzy(a(depth - 1))))
        yield MutualB(a0, id)
    a(3)
  }

  // Finite values only: JSON has no NaN or infinity. Decimals within jsoniter's default precision (34 digits), which rounds longer ones.
  private val genDecimal: Gen[BigDecimal] =
    Gen.zip(Arbitrary.arbitrary[Long], Gen.choose(-5, 5)).map { case (unscaled, scale) => BigDecimal(unscaled, scale) }
  given Arbitrary[Numbers] = Arbitrary(
    for {
      b <- Arbitrary.arbitrary[Byte]
      s <- Arbitrary.arbitrary[Short]
      i <- Arbitrary.arbitrary[Int]
      l <- Arbitrary.arbitrary[Long]
      f <- Gen.chooseNum(Float.MinValue, Float.MaxValue)
      d <- Gen.chooseNum(Double.MinValue, Double.MaxValue)
      bd <- genDecimal
      bi <- Arbitrary.arbitrary[Long].map(BigInt(_) * BigInt(Long.MaxValue))
      jbd <- genDecimal
      jbi <- Arbitrary.arbitrary[Long].map(java.math.BigInteger.valueOf)
    } yield Numbers(b, s, i, l, f, d, bd, bi, jbd.bigDecimal, jbi)
  )
  given Arbitrary[ArrayHolder] = Arbitrary(
    for {
      ints <- Gen.containerOf[Array, Int](Arbitrary.arbitrary[Int])
      bytes <- Gen.containerOf[Array, Byte](Arbitrary.arbitrary[Byte])
      items <- Gen.containerOf[Array, FlatClass](Arbitrary.arbitrary[FlatClass])
    } yield ArrayHolder(ints, bytes, items)
  )
  given [A: Arbitrary]: Arbitrary[GenericBox[A]] = Arbitrary(
    for (value <- Arbitrary.arbitrary[A]; values <- Gen.listOf(Arbitrary.arbitrary[A])) yield GenericBox(value, values)
  )
  given Arbitrary[StatusOk] = Arbitrary(Arbitrary.arbitrary[Int].map(StatusOk(_)))
  given Arbitrary[StatusInternalError.type] = Arbitrary(Gen.const(StatusInternalError))
}
