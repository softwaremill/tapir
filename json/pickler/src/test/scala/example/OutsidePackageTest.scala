package example

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.json.pickler.{Pickler, SchemaJsonAgreement}

/** Generated code must compile without access to anything package-private in `sttp`. */
class OutsidePackageTest extends AnyFlatSpec with Matchers {
  import OutsidePackageTest.*

  it should "derive a pickler using every runtime helper" in {
    val pickler = Pickler.derived[Drawing]
    val value = Drawing(
      List(Circle(1.5), Empty),
      Some("d"),
      java.time.OffsetDateTime.parse("2024-01-01T10:00Z"),
      new java.math.BigDecimal("1.25"),
      Left(1)
    )
    val json = pickler.toCodec.encode(value)
    json shouldBe
      """{"shapes":[{"$type":"Circle","r":1.5},{"$type":"Empty"}],"name":"d","at":"2024-01-01T10:00:00Z","amount":1.25,"choice":1}"""
    pickler.toCodec.decode(json) shouldBe sttp.tapir.DecodeResult.Value(value)
    SchemaJsonAgreement.mismatches(pickler.schema, ujson.read(json)) shouldBe Nil
  }

  it should "derive in a generic method" in {
    def boxed[A: Pickler]: Pickler[Box[A]] = Pickler.derived[Box[A]]
    boxed[Int](using Pickler.derived).schema.name shouldBe Some(
      sttp.tapir.Schema.SName("example.OutsidePackageTest.Box", List("scala.Int"))
    )
  }
}

object OutsidePackageTest {
  case class Box[A](value: A)
  sealed trait Shape
  case class Circle(r: Double) extends Shape
  case object Empty extends Shape
  case class Drawing(
      shapes: List[Shape],
      name: Option[String],
      at: java.time.OffsetDateTime,
      amount: java.math.BigDecimal,
      choice: Either[Int, String]
  )
}
