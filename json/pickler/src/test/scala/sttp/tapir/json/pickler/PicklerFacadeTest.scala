package sttp.tapir.json.pickler

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter, ReaderConfig, WriterConfig}
import sttp.tapir.DecodeResult.Value
import sttp.tapir.SchemaType.{SCoproduct, SOpenProduct, SProduct, SString}
import sttp.tapir.{DecodeResult, Schema, Validator}

import java.util.UUID
import scala.compiletime.testing.typeCheckErrors

/** The public surface of `Pickler` beyond `derived`: `derivedEnumeration`, `picklerForMap`, `asOption` / `asIterable` / `asArray`, the
  * `JsonCodec` bridge, and `Either`.
  */
class PicklerFacadeTest extends AnyFlatSpec with Matchers {
  import CodecFixtures.*
  import FacadeFixtures.*

  private def roundTrip[T](pickler: Pickler[T], value: T, expectedJson: String): Unit = {
    val codec = pickler.toCodec
    codec.encode(value) shouldBe expectedJson
    val _ = codec.decode(expectedJson) shouldBe Value(value)
  }

  behavior of "fromSchemaAndCodec"

  it should "build from an existing Schema and JsonValueCodec" in {
    val codec: JsonValueCodec[FlatClass] = new JsonValueCodec[FlatClass] {
      def nullValue: FlatClass = null
      def decodeValue(in: JsonReader, default: FlatClass): FlatClass = {
        val s = in.readString(null)
        val Array(a, b) = s.split('|')
        FlatClass(a.toInt, b)
      }
      def encodeValue(x: FlatClass, out: JsonWriter): Unit = out.writeVal(s"${x.fieldA}|${x.fieldB}")
    }
    val pickler = Pickler.fromSchemaAndCodec(Schema.string[FlatClass], codec)

    roundTrip(pickler, FlatClass(654, "field_b_value"), "\"654|field_b_value\"")
    pickler.schema.schemaType shouldBe SString()
  }

  behavior of "derivedEnumeration"

  it should "encode with a custom function (ordinal), for a nested enum" in {
    given Pickler[ColorEnum] = Pickler.derivedEnumeration[ColorEnum].customStringBased(_.ordinal.toString)
    roundTrip(Pickler.derived[Response], Response(ColorEnum.Pink, "pink!!"), """{"color":"1","description":"pink!!"}""")
  }

  it should "encode with a custom function over a parameterised enum case" in {
    given picklerColorEnum: Pickler[RichColorEnum] =
      Pickler.derivedEnumeration[RichColorEnum].customStringBased(enumValue => s"color-number-${enumValue.code}")
    roundTrip(Pickler.derived[RichColorResponse], RichColorResponse(RichColorEnum.Cyan), """{"color":"color-number-3"}""")
  }

  it should "document the custom encoding in the schema's enumeration validator" in {
    val pickler = Pickler.derivedEnumeration[ColorEnum].customStringBased(_.ordinal.toString)
    pickler.schema.schemaType shouldBe SString()
    pickler.schema.name shouldBe Pickler.derived[ColorEnum].schema.name
    val validator = pickler.schema.validator.asInstanceOf[Validator.Enumeration[ColorEnum]]
    validator.possibleValues shouldBe List(ColorEnum.Green, ColorEnum.Pink)
    validator.encode.flatMap(_(ColorEnum.Pink)) shouldBe Some("1")
    // the OpenAPI interpreter emits a named component for a *named* enumeration validator, as with `Pickler.derived`
    validator.name shouldBe pickler.schema.name
    validator.name shouldBe Pickler.derived[ColorEnum].schema.validator.asInstanceOf[Validator.Enumeration[ColorEnum]].name
  }

  it should "be equivalent to Pickler.derived when defaultStringBased" in {
    val viaBuilder = Pickler.derivedEnumeration[ColorEnum].defaultStringBased
    val viaDerived = Pickler.derived[ColorEnum]
    // Two expansions, two validator lambdas: compare structurally rather than with `shouldBe`.
    viaBuilder.schema.copy(validator = Validator.pass) shouldBe viaDerived.schema.copy(validator = Validator.pass)
    val encode = viaBuilder.schema.validator.asInstanceOf[Validator.Enumeration[ColorEnum]].encode.get
    ColorEnum.values.toList.map(encode) shouldBe ColorEnum.values.toList.map(
      viaDerived.schema.validator.asInstanceOf[Validator.Enumeration[ColorEnum]].encode.get
    )
    viaBuilder.toCodec.encode(ColorEnum.Pink) shouldBe viaDerived.toCodec.encode(ColorEnum.Pink)
    viaBuilder.toCodec.encode(ColorEnum.Pink) shouldBe "\"Pink\""
  }

  it should "work for a sealed hierarchy of objects, not only Scala 3 enums" in {
    given Pickler[SealedVariant] = Pickler.derivedEnumeration[SealedVariant].customStringBased(_.toString.toLowerCase)
    roundTrip(Pickler.derived[SealedVariantContainer], SealedVariantContainer(VariantB), """{"v":"variantb"}""")
  }

  it should "reject an unknown string on decode" in {
    val codec = Pickler.derivedEnumeration[ColorEnum].customStringBased(_.ordinal.toString).toCodec
    codec.decode("\"7\"") should not be a[Value[?]]
  }

  it should "fail fast when the encoding is not injective" in {
    an[IllegalArgumentException] should be thrownBy Pickler.derivedEnumeration[ColorEnum].customStringBased(_ => "same")
  }

  it should "render the cases as numbers, in the JSON and in the schema, when customIntBased" in {
    val pickler = Pickler.derivedEnumeration[RichColorEnum].customIntBased(_.code)
    roundTrip(pickler, RichColorEnum.Cyan, "3")
    pickler.toCodec.decode("4") should not be a[Value[?]]
    pickler.schema.schemaType shouldBe sttp.tapir.SchemaType.SInteger[RichColorEnum]()
    val validator = pickler.schema.validator.asInstanceOf[Validator.Enumeration[RichColorEnum]]
    validator.encode.flatMap(_(RichColorEnum.Cyan)) shouldBe Some(3)
    SchemaJsonAgreement.mismatches(pickler.schema, ujson.read("3")) shouldBe Nil
    an[IllegalArgumentException] should be thrownBy Pickler.derivedEnumeration[ColorEnum].customIntBased(_ => 1)
  }

  it should "reject a hierarchy with non-singleton cases" in {
    typeCheckErrors("Pickler.derivedEnumeration[ErrorCode]").map(_.message).mkString should include("cases with fields: ")
    typeCheckErrors("Pickler.derivedEnumeration[FlatClass]").map(_.message).mkString should include("is not one")
  }

  it should "reject oneOfUsingField for enums" in {
    // jsoniter cannot build a codec for a single parameterised enum case (`JsonCodecMaker.make[RichColorEnum.Cyan.type]`
    // fails to type-check), so the children here are only typed, which is all the rejection needs.
    val errors = typeCheckErrors("""
      given picklerRichColor: Pickler[RichColorEnum] =
        Pickler.oneOfUsingField[RichColorEnum, Int](_.code, codeInt => s"code-$codeInt")(
          3 -> (null: Pickler[RichColorEnum.Cyan.type]),
          18 -> (null: Pickler[RichColorEnum.Magenta.type])
        )""").map(_.message).mkString
    errors should include("derivedEnumeration")
    // A case object on its own, outside its hierarchy, is an empty object -- which is what its schema (an `SProduct`
    // with no fields) documents. Only as a member of an all-singleton hierarchy is it a bare string.
    Pickler.derived[VariantA.type].toCodec.encode(VariantA) shouldBe "{}"
    Pickler.derived[VariantA.type].schema.schemaType shouldBe SProduct[VariantA.type](Nil)
  }

  it should "derive a case of an enum with parameters on its own, as an empty object" in {
    val pickler = Pickler.derived[RichColorEnum.Cyan.type]
    pickler.toCodec.encode(RichColorEnum.Cyan) shouldBe "{}"
    pickler.toCodec.decode("""{"ignored":1}""") shouldBe Value(RichColorEnum.Cyan)
    pickler.toCodec.decode("1") shouldBe a[DecodeResult.Error]
    pickler.schema.schemaType shouldBe SProduct[RichColorEnum.Cyan.type](Nil)
  }

  behavior of "picklerForMap"

  it should "derive picklers for Map with non-String key" in {
    import sttp.tapir.json.pickler.generic.auto.*
    given picklerMap: Pickler[Map[UUID, SimpleTestResult]] = Pickler.picklerForMap(_.toString, UUID.fromString)
    val pickler = Pickler.derived[ClassWithMapCustomKey]
    val uuid1: UUID = UUID.fromString("2c2b1cf3-5f2e-4a0b-9d3a-7d1a4e0b1c01") // fixed: no `randomUUID` on Scala.js
    val uuid2: UUID = UUID.fromString("9e0e3b8d-1d51-4c3f-8f0e-6a2c1b7d2f02")
    val obj = ClassWithMapCustomKey(Map((uuid1, SimpleTestResult("result3")), (uuid2, SimpleTestResult("result4"))))

    roundTrip(pickler, obj, s"""{"field":{"$uuid1":{"msg":"result3"},"$uuid2":{"msg":"result4"}}}""")
    {
      import sttp.tapir.generic.auto.*
      picklerMap.schema shouldBe Schema.schemaForMap[UUID, SimpleTestResult](_.toString)
      given Schema[Map[UUID, SimpleTestResult]] = picklerMap.schema
      pickler.schema shouldBe Schema.derived[ClassWithMapCustomKey]
    }
  }

  it should "decode an empty map and reject a malformed one" in {
    val codec = Pickler.picklerForMap[Int, String](_.toString, _.toInt)(using Pickler.derived[String]).toCodec
    codec.decode("{}") shouldBe Value(Map.empty[Int, String])
    codec.encode(Map(1 -> "a", 2 -> "b")) shouldBe """{"1":"a","2":"b"}"""
    codec.decode("""{"x":"a"}""") should not be a[Value[?]]
  }

  it should "report a key the parser rejects as a decoding error with a message, not as an escaped exception" in {
    val codec = Pickler.picklerForMap[UUID, Int](_.toString, UUID.fromString)(using Pickler.derived[Int]).toCodec
    val result = codec.decode("""{"not-a-uuid":1}""")
    val error = result.asInstanceOf[sttp.tapir.DecodeResult.Error].error.asInstanceOf[sttp.tapir.DecodeResult.Error.JsonDecodeException]
    error.errors.map(_.msg).mkString should include("illegal map key 'not-a-uuid'")
  }

  it should "still require picklerForMap for a non-String key in structural derivation" in {
    typeCheckErrors("""Pickler.derived[ClassWithMapCustomKey]""").map(_.message).mkString should include(
      "Cannot derive Pickler for a Map with non-String keys (java.util.UUID)"
    )
  }

  behavior of "asOption / asIterable / asArray"

  it should "wrap a pickler in Option, with null for None" in {
    val pickler = Pickler.derived[FlatClass].asOption
    pickler.schema shouldBe Pickler.derived[FlatClass].schema.asOption
    roundTrip(pickler, Some(FlatClass(1, "a")), """{"fieldA":1,"fieldB":"a"}""")
    // The jsoniter codec writes `null`; tapir's `Codec.json` then maps `None` of an optional schema to an empty body.
    com.github.plokhotnyuk.jsoniter_scala.core.writeToString(None: Option[FlatClass])(using pickler.codec) shouldBe "null"
    pickler.toCodec.encode(None) shouldBe ""
    pickler.toCodec.decode("") shouldBe Value(None)
    pickler.toCodec.decode("null") shouldBe Value(None)
  }

  it should "wrap a pickler in a collection" in {
    val pickler = Pickler.derived[FlatClass].asIterable[Vector]
    pickler.schema shouldBe Pickler.derived[FlatClass].schema.asIterable[Vector]
    roundTrip(pickler, Vector(FlatClass(1, "a"), FlatClass(2, "b")), """[{"fieldA":1,"fieldB":"a"},{"fieldA":2,"fieldB":"b"}]""")
    roundTrip(pickler, Vector.empty, "[]")
  }

  it should "wrap a pickler in an Array" in {
    val pickler = Pickler.derived[Int].asArray
    pickler.schema shouldBe Pickler.derived[Int].schema.asArray
    pickler.toCodec.encode(Array(1, 2, 3)) shouldBe "[1,2,3]"
    pickler.toCodec.decode("[1,2,3]").map(_.toList) shouldBe Value(List(1, 2, 3))
  }

  it should "agree with structural derivation of the same wrapper" in {
    val wrapped = Pickler.derived[FlatClass].asIterable[List]
    val structural = Pickler.derived[List[FlatClass]]
    val value = List(FlatClass(1, "a"))
    wrapped.toCodec.encode(value) shouldBe structural.toCodec.encode(value)
    wrapped.schema.schemaType shouldBe structural.schema.schemaType
  }

  behavior of "the JsonCodec bridge"

  it should "make jsonBody resolve from a given Pickler" in {
    given Pickler[FlatClass] = Pickler.derived[FlatClass]
    val body = jsonBody[FlatClass]
    body.codec.encode(FlatClass(1, "a")) shouldBe """{"fieldA":1,"fieldB":"a"}"""
    body.codec.schema shouldBe summon[Pickler[FlatClass]].schema
    summon[sttp.tapir.Codec.JsonCodec[FlatClass]].encode(FlatClass(1, "a")) shouldBe """{"fieldA":1,"fieldB":"a"}"""
  }

  it should "make core's customCodecJsonBody resolve too, through the implicit codec" in {
    import sttp.tapir.json.pickler.generic.auto.*
    val body = sttp.tapir.customCodecJsonBody[TopClass]
    body.codec.encode(TopClass("a", InnerClass(1))) shouldBe """{"fieldA":"a","fieldB":{"fieldA11":1}}"""
    jsonQuery[FlatClass]("q").codec.encode(FlatClass(1, "a")) shouldBe List("""{"fieldA":1,"fieldB":"a"}""")
  }

  behavior of "Either"

  it should "encode Either fields untagged, as tapir core's Codec.eitherRight does" in {
    val pickler = Pickler.derived[ClassWithEither]
    roundTrip(pickler, ClassWithEither("fieldA 1", Left("err1")), """{"fieldA":"fieldA 1","fieldB":"err1"}""")
    roundTrip(
      pickler,
      ClassWithEither("fieldA 2", Right(SimpleTestResult("it is fine"))),
      """{"fieldA":"fieldA 2","fieldB":{"msg":"it is fine"}}"""
    )
    {
      import sttp.tapir.generic.auto.*
      pickler.schema shouldBe Schema.derived[ClassWithEither]
    }
  }

  it should "document Either as an untagged coproduct of both sides" in {
    val schema = Pickler.derived[ClassWithEither].schema.schemaType.asInstanceOf[SProduct[ClassWithEither]].fields(1).schema
    val coproduct = schema.schemaType.asInstanceOf[SCoproduct[?]]
    coproduct.discriminator shouldBe None
    coproduct.subtypes.map(_.schemaType) shouldBe List(SString(), Pickler.derived[SimpleTestResult].schema.schemaType)
  }

  it should "derive Either as a root, with structural sides" in {
    val pickler = Pickler.derived[Either[List[Int], Status]]
    roundTrip(pickler, Left(List(1, 2)), "[1,2]")
    roundTrip(pickler, Right(StatusOk(200)), """{"$type":"StatusOk","oF":200}""")
    roundTrip(pickler, Right(StatusInternalError), """{"$type":"StatusInternalError"}""")
  }

  it should "prefer Right when both sides accept the value" in {
    Pickler.derived[Either[String, String]].toCodec.decode("\"x\"") shouldBe Value(Right("x"))
  }

  it should "fall back to Left when the Right codec fails with something other than a JsonReaderException" in {
    // `UUID.fromString` throws an `IllegalArgumentException`, which is not jsoniter's exception type.
    given Pickler[Map[UUID, Int]] = Pickler.picklerForMap[UUID, Int](_.toString, UUID.fromString)(using Pickler.derived[Int])
    val codec = Pickler.derived[Either[Map[String, Int], Map[UUID, Int]]].toCodec
    codec.decode("""{"k":1}""") shouldBe Value(Left(Map("k" -> 1)))
    codec.decode("""{"2c2b1cf3-5f2e-4a0b-9d3a-7d1a4e0b1c01":1}""") shouldBe
      Value(Right(Map(UUID.fromString("2c2b1cf3-5f2e-4a0b-9d3a-7d1a4e0b1c01") -> 1)))
  }

  it should "honour a user pickler for one side" in {
    given Pickler[SimpleTestResult] =
      Pickler.derived[SimpleTestResult](using PicklerConfiguration.default.withScreamingSnakeCaseMemberNames)
    roundTrip(
      Pickler.derived[ClassWithEither],
      ClassWithEither("a", Right(SimpleTestResult("r"))),
      """{"fieldA":"a","fieldB":{"MSG":"r"}}"""
    )
  }

  behavior of "ReaderConfig"

  it should "leave jsoniter's hex dump out of decode errors by default, also inside an Either" in {
    val hexDump = "+----------+"
    def message(result: DecodeResult[?]): String = result match {
      case DecodeResult.Error(_, e: DecodeResult.Error.JsonDecodeException) => e.underlying.getMessage
      case other                                                            => fail(s"expected a JSON decode error, got $other")
    }
    // Control: jsoniter's own default includes it.
    val withDump = scala.util.Try(
      com.github.plokhotnyuk.jsoniter_scala.core.readFromString[Int]("x", ReaderConfig)(using Pickler.derived[Int].codec)
    )
    withDump.failed.get.getMessage should include(hexDump)
    message(Pickler.derived[Int].toCodec.decode("x")) should not include hexDump
    message(Pickler.derived[ClassWithEither].toCodec.decode("""{"fieldA":"a","fieldB":1}""")) should not include hexDump
  }

  it should "decode using the ReaderConfig given in scope" in {
    val body = "1 trailing"
    jsonBody[Int](using Pickler.derived[Int]).codec.decode(body) shouldBe a[DecodeResult.Error]

    {
      given ReaderConfig = ReaderConfig.withCheckForEndOfInput(false)
      jsonBody[Int](using Pickler.derived[Int]).codec.decode(body) shouldBe Value(1)
    }
  }

  it should "decode the values inside an Either using the ReaderConfig given in scope" in {
    val hexDump = "+----------+"
    def message(result: DecodeResult[?]): String = result match {
      case DecodeResult.Error(_, e: DecodeResult.Error.JsonDecodeException) => e.underlying.getMessage
      case other                                                            => fail(s"expected a JSON decode error, got $other")
    }
    given ReaderConfig = Pickler.defaultReaderConfig.withAppendHexDumpToParseException(true)
    message(Pickler.derived[ClassWithEither].toCodec.decode("""{"fieldA":"a","fieldB":1}""")) should include(hexDump)
    Pickler.derived[ClassWithEither].toCodec.decode("""{"fieldA":"a","fieldB":{"msg":"m"}}""") shouldBe
      Value(ClassWithEither("a", Right(SimpleTestResult("m"))))
  }

  behavior of "WriterConfig"

  it should "encode using the WriterConfig given in scope" in {
    given WriterConfig = WriterConfig.withIndentionStep(2)
    jsonBody[FlatClass](using Pickler.derived[FlatClass]).codec.encode(FlatClass(1, "b")) shouldBe
      "{\n  \"fieldA\": 1,\n  \"fieldB\": \"b\"\n}"
  }
}

object FacadeFixtures {
  import CodecFixtures.SimpleTestResult
  case class ClassWithEither(fieldA: String, fieldB: Either[String, SimpleTestResult])
  case class ClassWithMapCustomKey(field: Map[UUID, SimpleTestResult])
}
