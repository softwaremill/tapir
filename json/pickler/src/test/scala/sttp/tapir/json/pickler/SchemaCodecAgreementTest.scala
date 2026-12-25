package sttp.tapir.json.pickler

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}
import org.scalacheck.Arbitrary
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks
import sttp.tapir.ValidationResult
import sttp.tapir.DecodeResult.Error.JsonError

/** For generated values of every fixture, under every configuration: the JSON the codec writes has the shape the schema documents
  * (`SchemaJsonAgreement`), and decodes back to the value. This is the entire reason for deriving the two together -- the property the
  * string assertions in the other suites only sample.
  */
class SchemaCodecAgreementTest extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks {
  import CodecFixtures.{MutualA, Node, Tree}
  import Fixtures.*
  import PropertyFixtures.*
  import Generators.given

  /** The jsoniter codec is used directly: the tapir `Codec` on top of it maps `None` of an optional root to an empty body
    * (`Codec.anyString`), which is not JSON and not this module's doing.
    */
  private def agree[T: Arbitrary](pickler: Pickler[T]): Unit = agreeComparing(pickler)(identity)

  /** As [[agree]], comparing the decoded value with the written one through `comparable` (arrays have no structural equality).
    *
    * Also the other direction: the JSON without any one field the schema documents as optional still decodes.
    */
  private def agreeComparing[T: Arbitrary](pickler: Pickler[T])(comparable: T => Any): Unit = {
    given com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec[T] = pickler.codec
    forAll { (value: T) =>
      val json = writeToString(value)
      val mismatches = SchemaJsonAgreement.mismatches(pickler.schema, ujson.read(json))
      withClue(s"value $value encoded as $json under schema ${pickler.schema}:\n") {
        mismatches shouldBe Nil
      }
      comparable(readFromString[T](json)) shouldBe comparable(value)
      // A sample per value: every subset would make the property quadratic in the size of the generated value.
      SchemaJsonAgreement.withoutOneOptionalField(pickler.schema, ujson.read(json)).take(8).map(ujson.write(_)).foreach { omitted =>
        scala.util.Try(readFromString[T](omitted)).failed.foreach { error =>
          fail(s"$omitted, documented as valid by schema ${pickler.schema}, failed to decode: $error")
        }
      }
    }
  }

  /** Every configuration knob that changes the wire format; the schema has to follow each one. */
  private inline def agreeUnderEveryConfiguration[T: Arbitrary]: Unit = {
    agree(Pickler.derived[T](using PicklerConfiguration.default))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withSnakeCaseMemberNames))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withScreamingSnakeCaseMemberNames))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withKebabCaseMemberNames))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withToEncodedName(_.toUpperCase)))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withDiscriminator("kind")))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withSnakeCaseDiscriminatorValues))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withKebabCaseDiscriminatorValues))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withScreamingSnakeCaseDiscriminatorValues))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withFullDiscriminatorValues))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withFullSnakeCaseDiscriminatorValues))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withFullKebabCaseDiscriminatorValues))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withToDiscriminatorValue(_.fullName.toUpperCase)))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withTransientNone(false)))
    agree(Pickler.derived[T](using PicklerConfiguration.default.withTransientNone(false).withSnakeCaseMemberNames))
    agree(
      Pickler.derived[T](using
        PicklerConfiguration.default.withSnakeCaseMemberNames.withDiscriminator("t").withFullKebabCaseDiscriminatorValues
      )
    )
  }

  behavior of "SchemaJsonAgreement"

  it should "require seconds in a date-time" in {
    val schema = sttp.tapir.Schema.schemaForOffsetDateTime
    SchemaJsonAgreement.mismatches(schema, ujson.Str("2024-01-01T10:00:00Z")) shouldBe Nil
    SchemaJsonAgreement.mismatches(schema, ujson.Str("2024-01-01T10:00Z")) should not be empty
  }

  it should "reject a malformed uuid" in {
    SchemaJsonAgreement.mismatches(sttp.tapir.Schema.schemaForUUID, ujson.Str("not-a-uuid")) should not be empty
  }

  behavior of "schema/codec agreement"

  it should "hold for products" in {
    agreeUnderEveryConfiguration[FlatClass]
    agreeUnderEveryConfiguration[TopClass]
    agreeUnderEveryConfiguration[TopClass2]
    agreeUnderEveryConfiguration[ClassWithValues]
    agreeUnderEveryConfiguration[ClassWithScalaDefault]
    agreeUnderEveryConfiguration[CodecFixtures.ClassWithSomeDefault]
  }

  it should "hold for optional fields" in {
    agreeUnderEveryConfiguration[FlatClassWithOption]
    agreeUnderEveryConfiguration[NestedClassWithOption]
  }

  it should "hold for collections and maps" in {
    agreeUnderEveryConfiguration[FlatClassWithList]
    agreeUnderEveryConfiguration[NestedClassWithList]
    agreeUnderEveryConfiguration[ClassWithMap]
  }

  it should "hold for Either" in {
    agreeUnderEveryConfiguration[ClassWithEither]
  }

  it should "hold for sealed hierarchies" in {
    agreeUnderEveryConfiguration[ErrorCodeHolder]
    agreeUnderEveryConfiguration[StatusResponse]
    agreeUnderEveryConfiguration[Status]
    agreeUnderEveryConfiguration[NotAllSealedVariant]
    agreeUnderEveryConfiguration[Entity]
  }

  it should "hold for enumerations" in {
    agreeUnderEveryConfiguration[SealedVariantContainer]
    agreeUnderEveryConfiguration[Response]
    agreeUnderEveryConfiguration[RichColorResponse]
    agree(Pickler.derivedEnumeration[ColorEnum].customStringBased(_.ordinal.toString))
    agree(Pickler.derivedEnumeration[RichColorEnum].customStringBased(c => s"color-${c.code}"))
    agree(Pickler.derivedEnumeration[RichColorEnum].customIntBased(_.code))
  }

  it should "hold for recursive types" in {
    agreeUnderEveryConfiguration[Tree]
    agreeUnderEveryConfiguration[Node]
    agreeUnderEveryConfiguration[MutualA]
  }

  it should "hold for java.time and UUID leaves, including their formats" in {
    agree(Pickler.derived[TimeLeaves])
  }

  it should "hold for every kind of number" in {
    agree(Pickler.derived[Numbers])
  }

  it should "hold for arrays" in {
    agreeComparing(Pickler.derived[ArrayHolder])(a => (a.ints.toList, a.bytes.toList, a.items.toList))
  }

  it should "hold for a generic case class" in {
    agree(Pickler.derived[GenericBox[Int]])
    agree(Pickler.derived[GenericBox[FlatClass]])
  }

  it should "hold for a subtype of a sealed hierarchy derived on its own" in {
    agreeUnderEveryConfiguration[StatusOk]
    agree(Pickler.derived[StatusInternalError.type])
  }

  it should "hold for a case class with more than 22 fields" in {
    agree(Pickler.derived[Wide])
  }

  it should "hold for a case class with several parameter lists" in {
    val pickler = Pickler.derived[MultipleParameterLists]
    agree(pickler)
    // `b` is not part of the case class's equality, which `agree` relies on.
    pickler.toCodec.decode(pickler.toCodec.encode(MultipleParameterLists(1)("x"))).map(_.b) shouldBe sttp.tapir.DecodeResult.Value("x")
  }

  it should "hold for Java enums" in {
    agree(Pickler.derived[WithJavaEnums])
  }

  it should "hold for a sealed hierarchy with a generic subtype" in {
    agreeUnderEveryConfiguration[Opt[Int]]
  }

  it should "hold for types compiled in another module, read from TASTy" in {
    agreeUnderEveryConfiguration[ValidationResult]
    agree(Pickler.derived[JsonError])
  }

  it should "hold for non-structural roots" in {
    agree(Pickler.derived[List[FlatClass]])
    agree(Pickler.derived[Option[Status]])
    agree(Pickler.derived[Map[String, Tree]])
    agree(Pickler.derived[Either[List[Int], Status]])
    agree(Pickler.derived[Array[Byte]])
  }

  it should "hold for a user pickler for a nested type" in {
    given Pickler[SimpleTestResult] =
      Pickler.derived[SimpleTestResult](using PicklerConfiguration.default.withScreamingSnakeCaseMemberNames)
    agree(Pickler.derived[ClassWithMap])
    agree(Pickler.derived[ClassWithEither])
  }

  it should "hold for oneOfUsingField" in {
    given Pickler[Status] = Pickler.oneOfUsingField[Status, Int](_.code, code => s"code-$code")(
      200 -> Pickler.derived[StatusOk],
      400 -> Pickler.derived[StatusBadRequest],
      500 -> Pickler.derived[StatusInternalError.type]
    )
    agree(summon[Pickler[Status]])
    agree(Pickler.derived[StatusResponse])
  }
}
