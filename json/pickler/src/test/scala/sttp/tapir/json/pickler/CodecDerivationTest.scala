package sttp.tapir.json.pickler

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.DecodeResult.Value
import sttp.tapir.Schema.annotations.encodedName
import sttp.tapir.SchemaType.{SCoproduct, SProduct, SString}
import sttp.tapir.{DecodeResult, Schema, Validator}

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}

import java.util.UUID

/** The codec half of a derived `Pickler`: the wire format for products, coproducts, enumerations, recursive types and non-structural roots,
  * plus the interaction with user-supplied instances and the agreement between the codec and the schema.
  */
class CodecDerivationTest extends AnyFlatSpec with Matchers {
  import CodecFixtures.*

  private def roundTrip[T](pickler: Pickler[T], value: T, expectedJson: String): Unit = {
    val codec = pickler.toCodec
    codec.encode(value) shouldBe expectedJson
    val _ = codec.decode(expectedJson) shouldBe Value(value)
  }

  behavior of "codec derivation for products"

  it should "encode and decode a flat case class" in {
    roundTrip(Pickler.derived[FlatClass], FlatClass(44, "b_value"), """{"fieldA":44,"fieldB":"b_value"}""")
  }

  it should "encode and decode nested case classes" in {
    roundTrip(
      Pickler.derived[TopClass],
      TopClass("field_a_value", InnerClass(7954)),
      """{"fieldA":"field_a_value","fieldB":{"fieldA11":7954}}"""
    )
  }

  it should "apply a member-name transformation given as a local given" in {
    // note `fieldA11 -> field_a11`, not `field_a_11`
    given config: PicklerConfiguration = PicklerConfiguration.default.withSnakeCaseMemberNames
    roundTrip(
      Pickler.derived[TopClass],
      TopClass("field_a_value", InnerClass(7954)),
      """{"field_a":"field_a_value","field_b":{"field_a11":7954}}"""
    )
  }

  it should "apply a member-name transformation given as an arbitrary evaluable function" in {
    given PicklerConfiguration = PicklerConfiguration.default.withToEncodedName(_.toUpperCase())
    roundTrip(Pickler.derived[FlatClass], FlatClass(1, "x"), """{"FIELDA":1,"FIELDB":"x"}""")
  }

  it should "honour @encodedName on a field, which beats the configured transformation" in {
    given PicklerConfiguration = PicklerConfiguration.default.withSnakeCaseMemberNames
    roundTrip(
      Pickler.derived[TopClass2],
      TopClass2("field_a_value", AnnotatedInnerClass("f-a-value", "f-b-value")),
      """{"field_a":"field_a_value","field_b":{"encoded_field-a":"f-a-value","field_b":"f-b-value"}}"""
    )
  }

  it should "keep field renames local to their class (design: one JsonCodecMaker.make per class)" in {
    // `Outer.name` and `Inner.name` share a Scala name but not an encoding. A single graph-wide
    // `fieldNameMapper` could not express this; per-class configurations can.
    roundTrip(
      Pickler.derived[SameFieldNameOuter],
      SameFieldNameOuter("o", SameFieldNameInner("i")),
      """{"name":"o","inner":{"inner_name":"i"}}"""
    )
  }

  it should "encode and decode Options, omitting None by default" in {
    val flat = Pickler.derived[FlatClassWithOption].toCodec
    val nested = Pickler.derived[NestedClassWithOption].toCodec
    flat.encode(FlatClassWithOption("fieldA value", Some(-4018), true)) shouldBe
      """{"fieldA":"fieldA value","fieldB":-4018,"fieldC":true}"""
    nested.encode(NestedClassWithOption(Some(FlatClassWithOption("fieldA value2", None, true)))) shouldBe
      """{"innerField":{"fieldA":"fieldA value2","fieldC":true}}"""
    flat.encode(FlatClassWithOption("fieldA value", None, true)) shouldBe """{"fieldA":"fieldA value","fieldC":true}"""
    flat.decode("""{"fieldA":"x","fieldC":false}""") shouldBe Value(FlatClassWithOption("x", None, false))
    flat.decode("""{"fieldA":"x","fieldB":null,"fieldC":false}""") shouldBe Value(FlatClassWithOption("x", None, false))
  }

  it should "derive the same schema as Schema.derived for Option and Array fields" in {
    import sttp.tapir.generic.auto.*
    Pickler.derived[NestedClassWithOption].schema shouldBe Schema.derived[NestedClassWithOption]
    Pickler.derived[NestedClassWithArray].schema shouldBe Schema.derived[NestedClassWithArray]
  }

  it should "encode None as null when transientNone is off" in {
    given PicklerConfiguration = PicklerConfiguration.default.withTransientNone(false)
    Pickler.derived[FlatClassWithOption].toCodec.encode(FlatClassWithOption("fieldA value2", None, true)) shouldBe
      """{"fieldA":"fieldA value2","fieldB":null,"fieldC":true}"""
  }

  it should "keep transientNone when other configuration options are set after it" in {
    given PicklerConfiguration = PicklerConfiguration.default.withTransientNone(false).withSnakeCaseMemberNames.withDiscriminator("t")
    Pickler.derived[FlatClassWithOption].toCodec.encode(FlatClassWithOption("a", None, true)) shouldBe
      """{"field_a":"a","field_b":null,"field_c":true}"""
  }

  it should "encode empty collections as [] and read a missing collection as empty" in {
    val flat = Pickler.derived[FlatClassWithList].toCodec
    val nested = Pickler.derived[NestedClassWithList].toCodec
    flat.encode(FlatClassWithList("fieldA value", List(64, -5))) shouldBe """{"fieldA":"fieldA value","fieldB":[64,-5]}"""
    nested.encode(NestedClassWithList(List(FlatClassWithList("a2", Nil), FlatClassWithList("a3", List(8, 9))))) shouldBe
      """{"innerField":[{"fieldA":"a2","fieldB":[]},{"fieldA":"a3","fieldB":[8,9]}]}"""
    flat.decode("""{"fieldA":"a"}""") shouldBe Value(FlatClassWithList("a", Nil))
  }

  it should "encode Array fields" in {
    val pickler = Pickler.derived[NestedClassWithArray]
    pickler.toCodec.encode(NestedClassWithArray(Array(FlatClassWithArray("a2", Array()), FlatClassWithArray("a3", Array(-10))))) shouldBe
      """{"innerField":[{"fieldA":"a2","fieldB":[]},{"fieldA":"a3","fieldB":[-10]}]}"""
  }

  it should "encode and decode a Map with String keys" in {
    // insertion order is preserved by an immutable Map with <= 4 entries
    roundTrip(
      Pickler.derived[ClassWithMap],
      ClassWithMap(Map("keyB" -> SimpleTestResult("result1"), "keyA" -> SimpleTestResult("result2"))),
      """{"field":{"keyB":{"msg":"result1"},"keyA":{"msg":"result2"}}}"""
    )
  }

  it should "unwrap AnyVal value classes, in the codec and in the schema alike" in {
    val pickler = Pickler.derived[ClassWithValues]
    val id = UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
    roundTrip(
      pickler,
      ClassWithValues(UserId(id), UserName("Alan"), 65),
      """{"id":"550e8400-e29b-41d4-a716-446655440000","name":"Alan","age":65}"""
    )
    val fields = pickler.schema.schemaType.asInstanceOf[SProduct[ClassWithValues]].fields
    fields.find(_.name.name == "name").get.schema.schemaType shouldBe SString()
  }

  it should "honour Scala default parameters when decoding, and still write fields equal to them" in {
    val codec = Pickler.derived[ClassWithScalaDefault].toCodec
    codec.encode(ClassWithScalaDefault("field-a-user-value", "msg104")) shouldBe """{"fieldA":"field-a-user-value","fieldB":"msg104"}"""
    codec.encode(ClassWithScalaDefault("field-a-default", "text b")) shouldBe """{"fieldA":"field-a-default","fieldB":"text b"}"""
    codec.decode("""{"fieldB":"msg205"}""") shouldBe Value(ClassWithScalaDefault("field-a-default", "msg205"))
  }

  it should "write None as null in a class with an Option field whose default is not None, so that it is read back as None" in {
    val pickler = Pickler.derived[ClassWithSomeDefault]
    roundTrip(pickler, ClassWithSomeDefault(None, None, 1), """{"count":null,"note":null,"id":1}""")
    roundTrip(pickler, ClassWithSomeDefault(Some(5), Some("n"), 1), """{"count":5,"note":"n","id":1}""")
    pickler.toCodec.decode("""{"id":1}""") shouldBe Value(ClassWithSomeDefault(Some(3), None, 1))
    SchemaJsonAgreement.mismatches(pickler.schema, ujson.read("""{"count":null,"note":null,"id":1}""")) shouldBe Nil
  }

  it should "read an empty collection back as empty, also when the field's default is not empty" in {
    roundTrip(Pickler.derived[ClassWithListDefault], ClassWithListDefault(Nil), """{"tags":[]}""")
    Pickler.derived[ClassWithListDefault].toCodec.decode("{}") shouldBe Value(ClassWithListDefault(List("a")))
  }

  it should "omit None in a class whose Option fields default to None" in {
    val pickler = Pickler.derived[ClassWithNoneDefault]
    roundTrip(pickler, ClassWithNoneDefault(None, None, 1), """{"id":1}""")
    pickler.toCodec.decode("""{"id":1,"count":null}""") shouldBe Value(ClassWithNoneDefault(None, None, 1))
  }

  it should "write None as null in every Option field when transientNone is off, whatever the defaults" in {
    given PicklerConfiguration = PicklerConfiguration.default.withTransientNone(false)
    roundTrip(Pickler.derived[ClassWithNoneDefault], ClassWithNoneDefault(None, None, 1), """{"count":null,"note":null,"id":1}""")
  }

  it should "work with `derives`" in {
    summon[Pickler[Book]].toCodec.encode(Book("John", "Hello")) shouldBe """{"author":"John","title":"Hello"}"""
    summon[Pickler[BookShelf]].toCodec.encode(BookShelf(List(Book("Alice", "Goodbye")))) shouldBe
      """{"books":[{"author":"Alice","title":"Goodbye"}]}"""
  }

  it should "work with `derives` on a generic type" in {
    roundTrip(summon[Pickler[DerivedBox[Book]]], DerivedBox(Book("a", "t")), """{"a":{"author":"a","title":"t"}}""")
    roundTrip(Pickler.derived[DerivedBox[String]], DerivedBox("s"), """{"a":"s"}""")
  }

  it should "derive in a generic method, using the type parameter's Pickler" in {
    def boxed[A: Pickler]: Pickler[Boxed[A]] = Pickler.derived[Boxed[A]]
    val pickler = boxed[Book]
    roundTrip(pickler, Boxed(Book("a", "t")), """{"value":{"author":"a","title":"t"}}""")
  }

  it should "name a type derived in a generic method by the type parameter's actual type" in {
    def boxed[A: Pickler]: Pickler[Boxed[A]] = Pickler.derived[Boxed[A]]
    def mapped[A: Pickler]: Pickler[Map[String, A]] = Pickler.derived[Map[String, A]]
    val boxedName = "sttp.tapir.json.pickler.CodecFixtures.Boxed"
    boxed[Int](using Pickler.derived).schema.name shouldBe Some(Schema.SName(boxedName, List("scala.Int")))
    boxed[String](using Pickler.derived).schema.name shouldBe Some(Schema.SName(boxedName, List("java.lang.String")))
    boxed[List[Book]](using Pickler.derived).schema.name shouldBe Some(
      Schema.SName(boxedName, List("scala.collection.immutable.List", "sttp.tapir.json.pickler.CodecFixtures.Book"))
    )
    boxed[Boxed[Int]](using boxed[Int](using Pickler.derived)).schema.name shouldBe Some(
      Schema.SName(boxedName, List(boxedName, "scala.Int"))
    )
    mapped[Int](using Pickler.derived).schema.name shouldBe Some(Schema.SName("Map", List("scala.Int")))
  }

  it should "name a generic method's type argument whose pickler is not derived" in {
    def boxed[A: Pickler]: Pickler[Boxed[A]] = Pickler.derived[Boxed[A]]
    val stringCodec = Pickler.derived[String].codec
    val named = Pickler.fromSchemaAndCodec(Schema.string[String].name(Schema.SName("my.Text")), stringCodec)
    boxed[String](using named).schema.name.map(_.typeParameterShortNames) shouldBe Some(List("my.Text"))
    // No name to take: the type parameter's own.
    val unnamed = Pickler.fromSchemaAndCodec(Schema.string[String], stringCodec)
    boxed[String](using unnamed).schema.name.map(_.typeParameterShortNames.map(_.split('.').last)) shouldBe Some(List("A"))
    boxed[Option[Int]](using Pickler.derived[Int].asOption).schema.name shouldBe Pickler.derived[Boxed[Option[Int]]].schema.name
    boxed[Array[Int]](using Pickler.derived[Int].asArray).schema.name shouldBe Pickler.derived[Boxed[Array[Int]]].schema.name
  }

  it should "name a generic method's higher-kinded type argument once" in {
    def boxedF[F[_]](using Pickler[F[Int]]): Pickler[Boxed[F[Int]]] = Pickler.derived[Boxed[F[Int]]]
    boxedF[List](using Pickler.derived).schema.name shouldBe Pickler.derived[Boxed[List[Int]]].schema.name
  }

  it should "use the constructor of a case class whose constructor is private where it is accessible" in {
    roundTrip(summon[Pickler[PrivateConstructor]], PrivateConstructor.of(1), """{"a":1}""")
  }

  it should "reject a case class whose constructor is private where it is not accessible" in {
    scala.compiletime.testing.typeCheckErrors("Pickler.derived[PrivateConstructor]").map(_.message).mkString should include(
      "cannot be accessed"
    )
  }

  it should "report an unknown field as skipped rather than failing" in {
    Pickler.derived[FlatClass].toCodec.decode("""{"fieldA":1,"fieldB":"x","extra":true}""") shouldBe Value(FlatClass(1, "x"))
  }

  behavior of "codec derivation for coproducts"

  it should "handle a mixed sealed hierarchy with the default $type discriminator" in {
    val codec = Pickler.derived[MyCaseClass].toCodec
    codec.encode(MyCaseClass(ErrorTimeout, "msg18")) shouldBe """{"fieldA":{"$type":"ErrorTimeout"},"fieldB":"msg18"}"""
    codec.encode(MyCaseClass(CustomError("customErrMsg"), "msg18")) shouldBe
      """{"fieldA":{"$type":"CustomError","msg":"customErrMsg"},"fieldB":"msg18"}"""
    codec.decode("""{"fieldA":{"$type":"CustomError","msg":"customErrMsg"},"fieldB":"msg18"}""") shouldBe
      Value(MyCaseClass(CustomError("customErrMsg"), "msg18"))
    codec.decode("""{"fieldA":{"$type":"ErrorTimeout"},"fieldB":"msg18"}""") shouldBe Value(MyCaseClass(ErrorTimeout, "msg18"))
  }

  it should "apply the member-name transformation to leaf fields too" in {
    // a named argument, which the configuration folding has to see through
    given PicklerConfiguration = PicklerConfiguration.default.withToEncodedName(toEncodedName = _.toUpperCase())
    val codec = Pickler.derived[MyCaseClass].toCodec
    codec.encode(MyCaseClass(ErrorTimeout, "msg18")) shouldBe """{"FIELDA":{"$type":"ErrorTimeout"},"FIELDB":"msg18"}"""
    codec.encode(MyCaseClass(CustomError("customErrMsg"), "msg18")) shouldBe
      """{"FIELDA":{"$type":"CustomError","MSG":"customErrMsg"},"FIELDB":"msg18"}"""
  }

  it should "apply a custom discriminator name" in {
    given PicklerConfiguration = PicklerConfiguration.default.withDiscriminator("kind")
    roundTrip(
      Pickler.derived[MyCaseClass],
      MyCaseClass(CustomError("customErrMsg2"), "msg19"),
      """{"fieldA":{"kind":"CustomError","msg":"customErrMsg2"},"fieldB":"msg19"}"""
    )
    roundTrip(Pickler.derived[MyCaseClass], MyCaseClass(ErrorNotFound, ""), """{"fieldA":{"kind":"ErrorNotFound"},"fieldB":""}""")
  }

  it should "apply a custom discriminator value function, in the JSON and in the schema" in {
    given PicklerConfiguration =
      PicklerConfiguration.default.withToDiscriminatorValue(n => n.fullName.substring(n.fullName.lastIndexOf(".") + 1).toLowerCase)
    val pickler = Pickler.derived[MyCaseClass]
    roundTrip(
      pickler,
      MyCaseClass(CustomError("customErrMsg3"), "msg20"),
      """{"fieldA":{"$type":"customerror","msg":"customErrMsg3"},"fieldB":"msg20"}"""
    )
    roundTrip(pickler, MyCaseClass(ErrorNotFound, ""), """{"fieldA":{"$type":"errornotfound"},"fieldB":""}""")
    SchemaJsonAgreement.mismatches(pickler.schema, ujson.read("""{"fieldA":{"$type":"customerror","msg":"m"},"fieldB":""}""")) shouldBe Nil
  }

  it should "use the first declared @encodedName of a type" in {
    roundTrip(Pickler.derived[Named], NamedLeaf(1), """{"$type":"first","a":1}""")
  }

  it should "refuse an @encodedName on a type whose argument is not a string literal" in {
    scala.compiletime.testing.typeCheckErrors("Pickler.derived[ComputedTypeName]").map(_.message).mkString should include(
      "@encodedName on sttp.tapir.json.pickler.CodecFixtures.ComputedTypeName must be a string literal"
    )
    scala.compiletime.testing.typeCheckErrors("Pickler.derived[ComputedCaseEnum]").map(_.message).mkString should include(
      "@encodedName on sttp.tapir.json.pickler.CodecFixtures.ComputedCase.type must be a string literal"
    )
  }

  it should "accept the discriminator anywhere in the object" in {
    Pickler.derived[MyCaseClass].toCodec.decode("""{"fieldA":{"msg":"late","$type":"CustomError"},"fieldB":"b"}""") shouldBe
      Value(MyCaseClass(CustomError("late"), "b"))
  }

  it should "use full kebab-case discriminator values" in {
    given PicklerConfiguration = PicklerConfiguration.default.withFullKebabCaseDiscriminatorValues
    roundTrip(
      Pickler.derived[StatusResponse],
      StatusResponse(StatusBadRequest(65)),
      """{"status":{"$type":"sttp.tapir.json.pickler.codec-fixtures.status-bad-request","bF":65}}"""
    )
  }

  it should "use short snake-case discriminator values" in {
    given PicklerConfiguration = PicklerConfiguration.default.withSnakeCaseDiscriminatorValues
    roundTrip(Pickler.derived[StatusResponse], StatusResponse(StatusBadRequest(1)), """{"status":{"$type":"status_bad_request","bF":1}}""")
    roundTrip(Pickler.derived[StatusResponse], StatusResponse(StatusInternalError), """{"status":{"$type":"status_internal_error"}}""")
  }

  it should "encode a leaf on its own with its discriminator, and document it" in {
    // `alwaysEmitDiscriminator`: a member of a sealed hierarchy carries its tag whenever it is written, not only
    // through the parent, so that the two encodings agree.
    roundTrip(Pickler.derived[StatusBadRequest], StatusBadRequest(7), """{"$type":"StatusBadRequest","bF":7}""")
    Pickler.derived[StatusBadRequest].schema.schemaType.asInstanceOf[SProduct[StatusBadRequest]].fields.map(_.name.encodedName) shouldBe
      List("bF", "$type")
    Pickler.derived[StatusBadRequest].toCodec.decode("""{"bF":7}""") shouldBe Value(StatusBadRequest(7))
  }

  it should "encode an all-singleton sealed trait as a bare string" in {
    roundTrip(Pickler.derived[SealedVariantContainer], SealedVariantContainer(VariantA), """{"v":"VariantA"}""")
  }

  it should "encode a Scala 3 enum as a bare string, dropping parameters" in {
    roundTrip(Pickler.derived[Response], Response(ColorEnum.Pink, "pink!!"), """{"color":"Pink","description":"pink!!"}""")
    roundTrip(Pickler.derived[RichColorResponse], RichColorResponse(RichColorEnum.Cyan), """{"color":"Cyan"}""")
    // no alphabetical reordering of cases
    roundTrip(Pickler.derived[NotAlphabetical], NotAlphabetical.Xyz, "\"Xyz\"")
  }

  it should "encode a Scala 3 enum with case-class cases as discriminated objects" in {
    roundTrip(Pickler.derived[Entity], Entity.Business("221B Baker Street"), """{"$type":"Business","address":"221B Baker Street"}""")
  }

  it should "treat a hierarchy mixing objects and case classes as discriminated objects" in {
    val codec = Pickler.derived[NotAllSealedVariant].toCodec
    codec.encode(NotAllSealedVariantA) shouldBe """{"$type":"NotAllSealedVariantA"}"""
    codec.encode(NotAllSealedVariantB(3)) shouldBe """{"$type":"NotAllSealedVariantB","innerField":3}"""
  }

  it should "flatten nested sealed hierarchies to their leaves" in {
    val codec = Pickler.derived[Animal].toCodec
    codec.encode(Hamster("h")) shouldBe """{"$type":"Hamster","name":"h"}"""
    codec.decode("""{"$type":"Hamster","name":"h"}""") shouldBe Value(Hamster("h"))
  }

  behavior of "codec derivation for recursive types"

  it should "handle self-recursion through a collection" in {
    roundTrip(
      Pickler.derived[Tree],
      Tree(1, List(Tree(2, Nil), Tree(3, List(Tree(4, Nil))))),
      """{"value":1,"children":[{"value":2,"children":[]},{"value":3,"children":[{"value":4,"children":[]}]}]}"""
    )
  }

  it should "handle mutual recursion between two case classes" in {
    roundTrip(
      Pickler.derived[MutualA],
      MutualA(Some(MutualB(Some(MutualA(None, 3)), 2)), 1),
      """{"b":{"a":{"id":3},"id":2},"id":1}"""
    )
  }

  it should "handle recursion through a sealed hierarchy" in {
    roundTrip(
      Pickler.derived[Node],
      Edge(1, Edge(2, SimpleNode(3))),
      """{"$type":"Edge","id":1,"source":{"$type":"Edge","id":2,"source":{"$type":"SimpleNode","id":3}}}"""
    )
  }

  it should "initialise `derives` picklers of types referring to each other, whichever is accessed first" in {
    DeadlockTimeout {
      val ping = summon[Pickler[Ping]]
      roundTrip(ping, Ping(Some(Pong(List(Ping(None))))), """{"pong":{"pings":[{}]}}""")
      SchemaJsonAgreement.mismatches(ping.schema, ujson.read("""{"pong":{"pings":[{}]}}""")) shouldBe Nil
      roundTrip(summon[Pickler[Pong]], Pong(List(Ping(None))), """{"pings":[{}]}""")
      val tock = summon[Pickler[Tock]]
      roundTrip(tock, Tock(List(Tick(Some(Tock(Nil))))), """{"ticks":[{"tock":{"ticks":[]}}]}""")
      SchemaJsonAgreement.mismatches(tock.schema, ujson.read("""{"ticks":[{"tock":{"ticks":[]}}]}""")) shouldBe Nil
      roundTrip(summon[Pickler[Tick]], Tick(None), """{}""")
    }
  }

  it should "initialise local `Pickler.derived` givens of types referring to each other" in {
    DeadlockTimeout {
      given a: Pickler[MutualA] = Pickler.derived
      given b: Pickler[MutualB] = Pickler.derived
      roundTrip(a, MutualA(Some(MutualB(None, 2)), 1), """{"b":{"id":2},"id":1}""")
      roundTrip(b, MutualB(Some(MutualA(None, 1)), 2), """{"a":{"id":1},"id":2}""")
    }
  }

  it should "use a hand-written given Pickler for a type referring back to the derived type" in {
    roundTrip(Pickler.derived[Order], Order(1, CustomerRef(7, Nil)), """{"id":1,"customer":7}""")
  }

  it should "use a given Pickler for a polymorphically recursive type nested in a derived given" in {
    roundTrip(Pickler.derived[PolyHolder], PolyHolder(PolyBox(PolyRec(1, None))), """{"box":{"rec":1}}""")
  }

  it should "derive mutually recursive types with a generic inline given calling Pickler.derived" in {
    import InlineGivenFixtures.given
    roundTrip(summon[Pickler[MutualA]], MutualA(Some(MutualB(None, 2)), 1), """{"b":{"id":2},"id":1}""")
  }

  behavior of "codec derivation for non-structural roots"

  it should "derive codecs for primitives, Options, collections and Maps at the root" in {
    Pickler.derived[Int].toCodec.encode(5) shouldBe "5"
    Pickler.derived[String].toCodec.encode("x") shouldBe "\"x\""
    Pickler.derived[Option[Int]].toCodec.encode(Some(1)) shouldBe "1"
    Pickler.derived[List[FlatClass]].toCodec.encode(List(FlatClass(1, "a"))) shouldBe """[{"fieldA":1,"fieldB":"a"}]"""
    Pickler.derived[Map[String, Int]].toCodec.encode(Map("a" -> 1)) shouldBe """{"a":1}"""
  }

  behavior of "user-supplied instances for nested types"

  it should "use a given Pickler for a nested type, for both the schema and the codec" in {
    given Pickler[SimpleTestResult] =
      Pickler.derived[SimpleTestResult](using PicklerConfiguration.default.withScreamingSnakeCaseMemberNames)
    val pickler = Pickler.derived[ClassWithMap]

    pickler.toCodec.encode(ClassWithMap(Map("k" -> SimpleTestResult("r")))) shouldBe """{"field":{"k":{"MSG":"r"}}}"""
    val valueSchema = pickler.schema.schemaType
      .asInstanceOf[SProduct[ClassWithMap]]
      .fields
      .head
      .schema
      .schemaType
      .asInstanceOf[sttp.tapir.SchemaType.SOpenProduct[?, SimpleTestResult]]
      .valueSchema
    valueSchema.schemaType.asInstanceOf[SProduct[SimpleTestResult]].fields.map(_.name.encodedName) shouldBe List("MSG")
  }

  it should "ignore a given Pickler for a subtype of a sealed hierarchy being derived" in {
    // it would write its own discriminator value, which the parent cannot read
    given Pickler[StatusBadRequest] = Pickler.derived[StatusBadRequest](using PicklerConfiguration.default.withFullDiscriminatorValues)
    roundTrip(Pickler.derived[StatusResponse], StatusResponse(StatusBadRequest(1)), """{"status":{"$type":"StatusBadRequest","bF":1}}""")
    // also when the parent is not part of the derivation
    roundTrip(Pickler.derived[LeafOnly], LeafOnly(StatusBadRequest(1)), """{"leaf":{"$type":"StatusBadRequest","bF":1}}""")
  }

  it should "mention the ignored Pickler when a subtype of a sealed hierarchy cannot be derived" in {
    scala.compiletime.testing
      .typeCheckErrors("""
      given Pickler[NonCaseLeaf] = ???
      Pickler.derived[NonCaseLeafHolder]
    """)
      .map(_.message)
      .mkString should include("a Pickler for a subtype of a sealed hierarchy is not used")
  }

  it should "still derive structurally when only generic.auto is in scope" in {
    // With `auto.*` imported, `summon[Pickler[InnerClass]]` inside the macro has a candidate: our own macro. It is
    // ignored, so that the type is derived structurally -- not loop, not error.
    import sttp.tapir.json.pickler.generic.auto.*
    val pickler = summon[Pickler[TopClass]]
    pickler.toCodec.encode(TopClass("a", InnerClass(1))) shouldBe """{"fieldA":"a","fieldB":{"fieldA11":1}}"""

    // and the same with a recursive type, where a nested derivation would never terminate
    summon[Pickler[Tree]].toCodec.encode(Tree(1, List(Tree(2, Nil)))) shouldBe """{"value":1,"children":[{"value":2,"children":[]}]}"""
  }

  it should "use a given Pickler whose own dependency comes from generic.auto" in {
    import sttp.tapir.json.pickler.generic.auto.*
    given [T](using p: Pickler[T]): Pickler[Boxed[T]] = Pickler.fromSchemaAndCodec(p.schema.as[Boxed[T]], unboxed(p.codec))
    summon[Pickler[BoxedHolder]].toCodec.encode(BoxedHolder(Boxed(InnerClass(1)))) shouldBe """{"boxed":{"fieldA11":1}}"""
  }

  it should "report every nested case class that has a given JsonValueCodec but no Pickler" in {
    val errors = scala.compiletime.testing
      .typeCheckErrors("""
      given JsonValueCodec[FlatClass] = null
      given JsonValueCodec[InnerClass] = null
      Pickler.derived[TwoCodecs]
    """)
      .map(_.message)
      .mkString
    errors should include("Found a JsonValueCodec[sttp.tapir.json.pickler.CodecFixtures.FlatClass]")
    errors should include("Found a JsonValueCodec[sttp.tapir.json.pickler.CodecFixtures.InnerClass]")
  }

  it should "refuse a given JsonValueCodec for a nested case class when no Pickler accompanies it" in {
    // jsoniter would honour the codec while the schema is still derived from the class -- exactly the drift the
    // single-expansion design exists to prevent. The user has to supply a Pickler, which carries both.
    scala.compiletime.testing
      .typeCheckErrors("""
      given com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec[SimpleTestResult] =
        new com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec[SimpleTestResult] {
          def nullValue: SimpleTestResult = null
          def decodeValue(in: com.github.plokhotnyuk.jsoniter_scala.core.JsonReader, default: SimpleTestResult): SimpleTestResult =
            SimpleTestResult(in.readString(null))
          def encodeValue(x: SimpleTestResult, out: com.github.plokhotnyuk.jsoniter_scala.core.JsonWriter): Unit = out.writeVal(x.msg)
        }
      Pickler.derived[ClassWithMap]
    """)
      .map(_.message)
      .mkString should include("Found a JsonValueCodec[sttp.tapir.json.pickler.CodecFixtures.SimpleTestResult]")
  }

  it should "refuse a given JsonValueCodec for the root type too" in {
    // `JsonCodecMaker.make[A]` never looks its own type up, so such a codec would be silently ignored.
    scala.compiletime.testing
      .typeCheckErrors("""
      given com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec[FlatClass] = null
      Pickler.derived[FlatClass]
    """)
      .map(_.message)
      .mkString should include("Found a JsonValueCodec[sttp.tapir.json.pickler.CodecFixtures.FlatClass]")
  }

  it should "refuse a given Schema for a nested or root case class when no Pickler accompanies it" in {
    val nested = scala.compiletime.testing
      .typeCheckErrors("""
      given sttp.tapir.Schema[SimpleTestResult] = sttp.tapir.Schema.string
      Pickler.derived[ClassWithMap]
    """)
      .map(_.message)
      .mkString
    nested should include("Found a Schema[sttp.tapir.json.pickler.CodecFixtures.SimpleTestResult]")
    nested should include("Pickler.fromSchemaAndCodec")
    scala.compiletime.testing
      .typeCheckErrors("""
      given sttp.tapir.Schema[FlatClass] = sttp.tapir.Schema.string
      Pickler.derived[FlatClass]
    """)
      .map(_.message)
      .mkString should include("Found a Schema[sttp.tapir.json.pickler.CodecFixtures.FlatClass]")
  }

  it should "not take tapir's automatic Schema derivation for a user's Schema" in {
    import sttp.tapir.generic.auto.*
    roundTrip(Pickler.derived[TopClass], TopClass("a", InnerClass(1)), """{"fieldA":"a","fieldB":{"fieldA11":1}}""")
  }

  behavior of "oneOfUsingField"

  it should "set discriminator values using oneOfUsingField" in {
    val picklerOk = Pickler.derived[StatusOk]
    val picklerBadRequest = Pickler.derived[StatusBadRequest]
    val picklerInternalError = Pickler.derived[StatusInternalError.type]

    given statusPickler: Pickler[Status] = Pickler.oneOfUsingField[Status, Int](_.code, codeInt => s"code-$codeInt")(
      200 -> picklerOk,
      400 -> picklerBadRequest,
      500 -> picklerInternalError
    )
    val picklerResponse = Pickler.derived[StatusResponse]

    roundTrip(picklerResponse, StatusResponse(StatusBadRequest(54)), """{"status":{"$type":"code-400","bF":54}}""")
    roundTrip(picklerResponse, StatusResponse(StatusInternalError), """{"status":{"$type":"code-500"}}""")

    // The schema documents the same values, on the discriminator field the codec actually writes (`$type`, not the
    // extractor's `code`, which core's `Schema.oneOfUsingField` would have documented).
    val discriminator = statusPickler.schema.schemaType.asInstanceOf[SCoproduct[Status]].discriminator.get
    discriminator.name.encodedName shouldBe "$type"
    discriminator.mapping.keySet shouldBe Set("code-200", "code-400", "code-500")
    statusPickler.schema.schemaType.asInstanceOf[SCoproduct[Status]].subtypes.flatMap(_.name) should contain(
      Pickler.derived[StatusOk].schema.name.get
    )
  }

  it should "set discriminator values with oneOfUsingField for a deeper hierarchy" in {
    sealed trait Status:
      def code: Int
    sealed trait DeeperStatus extends Status
    sealed trait DeeperStatus2 extends Status
    case class StatusOk(oF: Int) extends DeeperStatus {
      def code = 200
    }
    case class StatusBadRequest(bF: Int) extends DeeperStatus2 {
      def code = 400
    }
    case class Response(status: Status)
    val picklerOk = Pickler.derived[StatusOk]
    val picklerBadRequest = Pickler.derived[StatusBadRequest]

    given statusPickler: Pickler[Status] = Pickler.oneOfUsingField[Status, Int](_.code, codeInt => s"code-$codeInt")(
      200 -> picklerOk,
      400 -> picklerBadRequest
    )
    roundTrip(Pickler.derived[Response], Response(StatusOk(818)), """{"status":{"$type":"code-200","oF":818}}""")
  }

  it should "reject oneOfUsingField on a case class" in {
    scala.compiletime.testing
      .typeCheckErrors("""Pickler.oneOfUsingField[FlatClass, Int](_.fieldA, _.toString)(1 -> Pickler.derived[FlatClass])""")
      .map(_.message)
      .mkString should include("Pickler.oneOfUsingField can only be used with a sealed hierarchy or enum")
  }

  it should "derive the children of oneOfUsingField under the outer configuration, whatever the mapped picklers were derived with" in {
    // The mapped picklers only say which leaf a value selects. Had their schemas been taken as-is, the schema would
    // document `o_f` while the codec writes `oF`.
    val snake = Pickler.derived[StatusOk](using PicklerConfiguration.default.withSnakeCaseMemberNames)
    val pickler = Pickler.oneOfUsingField[Status, Int](_.code, code => s"code-$code")(
      200 -> snake,
      400 -> Pickler.derived[StatusBadRequest],
      500 -> Pickler.derived[StatusInternalError.type]
    )
    pickler.toCodec.encode(StatusOk(1)) shouldBe """{"$type":"code-200","oF":1}"""
    val ok = pickler.schema.schemaType.asInstanceOf[SCoproduct[Status]].subtypes.find(_.name.exists(_.fullName.endsWith("StatusOk"))).get
    ok.schemaType.asInstanceOf[SProduct[?]].fields.map(_.name.encodedName) shouldBe List("oF", "$type")
    SchemaJsonAgreement.mismatches(pickler.schema, ujson.read(pickler.toCodec.encode(StatusOk(1)))) shouldBe Nil
  }

  it should "reject an incomplete or ambiguous oneOfUsingField mapping" in {
    scala.compiletime.testing
      .typeCheckErrors("""Pickler.oneOfUsingField[Status, Int](_.code, code => s"code-$code")(200 -> Pickler.derived[StatusOk])""")
      .map(_.message)
      .mkString should include("does not map every case of the hierarchy; missing: ")
    scala.compiletime.testing
      .typeCheckErrors("""Pickler.oneOfUsingField[Status, Int](_.code, code => s"code-$code")(
        200 -> Pickler.derived[StatusOk], 200 -> Pickler.derived[StatusBadRequest], 500 -> Pickler.derived[StatusInternalError.type])""")
      .map(_.message)
      .mkString should include("several cases map to 'code-200'")
  }

  behavior of "schema/codec agreement"

  it should "document the discriminator values the codec writes" in {
    given PicklerConfiguration = PicklerConfiguration.default.withFullKebabCaseDiscriminatorValues
    val pickler = Pickler.derived[Status]
    val documented = pickler.schema.schemaType.asInstanceOf[SCoproduct[Status]].discriminator.get.mapping.keySet
    documented shouldBe Set(
      "sttp.tapir.json.pickler.codec-fixtures.status-ok",
      "sttp.tapir.json.pickler.codec-fixtures.status-bad-request",
      "sttp.tapir.json.pickler.codec-fixtures.status-internal-error"
    )
    pickler.toCodec.encode(StatusInternalError) shouldBe
      """{"$type":"sttp.tapir.json.pickler.codec-fixtures.status-internal-error"}"""
  }

  it should "name every kind of leaf the way jsoniter does (canary for jsoniter upgrades)" in {
    // The leaf-name mapper has no fallback: a leaf whose jsoniter name we predicted wrongly makes `JsonCodecMaker` fail
    // compilation. Nested case classes/objects, enum cases with and without parameters, and leaves below an
    // intermediate trait are all covered here.
    given PicklerConfiguration = PicklerConfiguration.default.withFullDiscriminatorValues
    val prefix = "sttp.tapir.json.pickler.CodecFixtures"
    roundTrip(Pickler.derived[Status], StatusInternalError, s"""{"$$type":"$prefix.StatusInternalError"}""")
    roundTrip(Pickler.derived[Status], StatusOk(1), s"""{"$$type":"$prefix.StatusOk","oF":1}""")
    roundTrip(Pickler.derived[Entity], Entity.Person("a", 1), s"""{"$$type":"$prefix.Entity.Person","first":"a","age":1}""")
    roundTrip(Pickler.derived[NotAllSealedVariant], NotAllSealedVariantA, s"""{"$$type":"$prefix.NotAllSealedVariantA"}""")
    roundTrip(Pickler.derived[Animal], Hamster("h"), s"""{"$$type":"$prefix.Hamster","name":"h"}""")
    roundTrip(Pickler.derived[RichColorEnum], RichColorEnum.Cyan, "\"Cyan\"")
    roundTrip(Pickler.derived[ColorEnum], ColorEnum.Pink, "\"Pink\"")
  }

  it should "document an all-singleton hierarchy as a string enumeration, matching the bare-string encoding" in {
    val pickler = Pickler.derived[SealedVariant]
    pickler.schema.schemaType shouldBe SString()
    pickler.schema.validator shouldBe a[Validator.Enumeration[?]]
    pickler.schema.validator.asInstanceOf[Validator.Enumeration[SealedVariant]].encode.flatMap(_(VariantB)) shouldBe Some("VariantB")
    pickler.toCodec.encode(VariantB) shouldBe "\"VariantB\""
  }

  it should "document field names the codec writes, with @encodedName and the configured transformation" in {
    given PicklerConfiguration = PicklerConfiguration.default.withKebabCaseMemberNames
    val pickler = Pickler.derived[AnnotatedInnerClass]
    val documented = pickler.schema.schemaType.asInstanceOf[SProduct[AnnotatedInnerClass]].fields.map(_.name.encodedName)
    documented shouldBe List("encoded_field-a", "field-b")
    pickler.toCodec.encode(AnnotatedInnerClass("a", "b")) shouldBe """{"encoded_field-a":"a","field-b":"b"}"""
  }

  it should "treat a type alias and the aliased type as one type" in {
    // Memoisation, user-pickler lookup and the codec vals are keyed by the *dealiased* type: a `given Pickler[UUID]`
    // must apply to a field typed with an alias of it, and a hierarchy referenced both ways gets one codec.
    given Pickler[UUID] = Pickler.fromSchemaAndCodec(
      Schema.string[UUID],
      new com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec[UUID] {
        def nullValue: UUID = null
        def decodeValue(in: com.github.plokhotnyuk.jsoniter_scala.core.JsonReader, default: UUID): UUID =
          UUID.fromString(in.readString(null).stripPrefix("id:"))
        def encodeValue(x: UUID, out: com.github.plokhotnyuk.jsoniter_scala.core.JsonWriter): Unit = out.writeVal(s"id:$x")
      }
    )
    val id = UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
    roundTrip(
      Pickler.derived[WithAliases],
      WithAliases(id, id, List(StatusOk(1)), StatusOk(2)),
      s"""{"a":"id:$id","b":"id:$id","statuses":[{"$$type":"StatusOk","oF":1}],"status":{"$$type":"StatusOk","oF":2}}"""
    )
    // the schema names the aliased types, not the aliases
    Pickler.derived[List[Id]].schema.name shouldBe Pickler.derived[List[UUID]].schema.name
  }

  it should "name parameterised types with flattened, fully qualified type arguments" in {
    Pickler.derived[Map[String, List[Option[FlatClass]]]].schema.name shouldBe Some(
      Schema.SName("Map", List("scala.collection.immutable.List", "scala.Option", "sttp.tapir.json.pickler.CodecFixtures.FlatClass"))
    )
    Pickler.derived[Boxed[List[Int]]].schema.name shouldBe Some(
      Schema.SName("sttp.tapir.json.pickler.CodecFixtures.Boxed", List("scala.collection.immutable.List", "scala.Int"))
    )
  }

  it should "agree with the schema-only entry point" in {
    Pickler.schemaFor[Status] shouldBe Pickler.derived[Status].schema
  }

  it should "compute every name once, so an arbitrary name function cannot give the schema and the JSON different names" in {
    // Both halves splice the same literal, computed at expansion time; neither re-evaluates the function at runtime.
    given PicklerConfiguration =
      PicklerConfiguration.default
        .withToEncodedName(n => n.toUpperCase.concat("_"))
        .withDiscriminator("k")
        .withFullSnakeCaseDiscriminatorValues
    val pickler = Pickler.derived[Status]
    val leaf = pickler.schema.schemaType.asInstanceOf[SCoproduct[Status]].subtypes.find(_.name.exists(_.fullName.endsWith("StatusOk"))).get
    leaf.schemaType.asInstanceOf[SProduct[?]].fields.map(_.name.encodedName) shouldBe List("OF_", "k")
    val discriminator = pickler.schema.schemaType.asInstanceOf[SCoproduct[Status]].discriminator.get
    discriminator.name.encodedName shouldBe "k"
    pickler.toCodec.encode(StatusOk(1)) shouldBe """{"k":"sttp.tapir.json.pickler.codec_fixtures.status_ok","OF_":1}"""
    discriminator.mapping.keySet should contain("sttp.tapir.json.pickler.codec_fixtures.status_ok")
    Pickler.schemaFor[Status] shouldBe pickler.schema
  }

  it should "explain a name function that cannot be evaluated at compile time" in {
    // `ConfigFixtures` is compiled in the same run, so it cannot be loaded at compile time.
    val errors = scala.compiletime.testing
      .typeCheckErrors("""
      given suffixed: PicklerConfiguration = PicklerConfiguration.default.withToEncodedName(_.concat(ConfigFixtures.suffix))
      Pickler.derived[FlatClass]
    """)
      .map(_.message)
      .mkString
    errors should include("`toEncodedName` could not be evaluated at compile time")
    errors should include("values and methods defined in the same module cannot be used")
  }

  it should "apply name functions using StringOps and string concatenation" in {
    def check(pickler: Pickler[FlatClass], expectedJson: String, expectedNames: List[String]): Unit = {
      roundTrip(pickler, FlatClass(1, "x"), expectedJson)
      val _ = pickler.schema.schemaType.asInstanceOf[SProduct[FlatClass]].fields.map(_.name.encodedName) shouldBe expectedNames
    }
    check(
      Pickler.derived[FlatClass](using PicklerConfiguration.default.withToEncodedName(_.reverse)),
      """{"Adleif":1,"Bdleif":"x"}""",
      List("Adleif", "Bdleif")
    )
    check(
      Pickler.derived[FlatClass](using PicklerConfiguration.default.withToEncodedName(n => n + "_")),
      """{"fieldA_":1,"fieldB_":"x"}""",
      List("fieldA_", "fieldB_")
    )
  }

  it should "evaluate configuration functions containing if and match" in {
    given PicklerConfiguration = PicklerConfiguration.default.withToEncodedName { n =>
      if (n == "fieldA") "a"
      else
        n match {
          case "fieldB" => "b"
          case other    => other
        }
    }
    roundTrip(Pickler.derived[FlatClass], FlatClass(1, "x"), """{"a":1,"b":"x"}""")
  }

  it should "use a configuration defined as an inline given in an object compiled in the same run" in {
    import ConfigFixtures.inlineSnakeCase
    Pickler.derived[TopClass].toCodec.encode(TopClass("a", InnerClass(1))) shouldBe """{"field_a":"a","field_b":{"field_a11":1}}"""
  }

  it should "point at inline given when a configuration in an object compiled in the same run cannot be evaluated" in {
    scala.compiletime.testing
      .typeCheckErrors("""
      import ConfigFixtures.nonInlineSnakeCase
      Pickler.derived[FlatClass]
    """)
      .map(_.message)
      .mkString should include("Define it as an `inline given`")
  }
}

object InlineGivenFixtures {
  inline given derivedPickler[T]: Pickler[T] = Pickler.derived[T]
}

object ConfigFixtures {
  inline given inlineSnakeCase: PicklerConfiguration = PicklerConfiguration.default.withSnakeCaseMemberNames
  // Its definition's tree is not kept by the compiler, so derivations in this compilation run cannot evaluate it.
  given nonInlineSnakeCase: PicklerConfiguration = PicklerConfiguration.default.withSnakeCaseMemberNames
  val suffix: String = "_"
}

object CodecFixtures {
  case class FlatClass(fieldA: Int, fieldB: String)
  case class TopClass(fieldA: String, fieldB: InnerClass)
  case class InnerClass(fieldA11: Int)
  case class TopClass2(fieldA: String, fieldB: AnnotatedInnerClass)
  case class AnnotatedInnerClass(@encodedName("encoded_field-a") fieldA: String, fieldB: String)
  case class SameFieldNameInner(@encodedName("inner_name") name: String)
  case class SameFieldNameOuter(name: String, inner: SameFieldNameInner)
  case class FlatClassWithOption(fieldA: String, fieldB: Option[Int], fieldC: Boolean)
  case class NestedClassWithOption(innerField: Option[FlatClassWithOption])
  case class FlatClassWithList(fieldA: String, fieldB: List[Int])
  case class NestedClassWithList(innerField: List[FlatClassWithList])
  case class FlatClassWithArray(fieldA: String, fieldB: Array[Int])
  case class NestedClassWithArray(innerField: Array[FlatClassWithArray])
  case class Book(author: String, title: String) derives Pickler
  case class BookShelf(books: List[Book]) derives Pickler
  case class SimpleTestResult(msg: String)
  case class ClassWithMap(field: Map[String, SimpleTestResult])
  case class UserId(value: UUID) extends AnyVal
  case class UserName(name: String) extends AnyVal
  case class ClassWithValues(id: UserId, name: UserName, age: Int)
  case class ClassWithScalaDefault(fieldA: String = "field-a-default", fieldB: String)
  case class ClassWithSomeDefault(count: Option[Int] = Some(3), note: Option[String] = None, id: Int)
  case class ClassWithNoneDefault(count: Option[Int] = None, note: Option[String], id: Int)
  case class ClassWithListDefault(tags: List[String] = List("a"))
  object EncodedNames { val computed: String = "computed" }
  @encodedName(EncodedNames.computed) case class ComputedTypeName(a: Int)
  sealed trait ComputedCaseEnum
  @encodedName(EncodedNames.computed) case object ComputedCase extends ComputedCaseEnum
  case object LiteralCase extends ComputedCaseEnum
  sealed trait Named
  @encodedName("first") @encodedName("second") case class NamedLeaf(a: Int) extends Named

  sealed trait ErrorCode
  case object ErrorNotFound extends ErrorCode
  case object ErrorTimeout extends ErrorCode
  case class CustomError(msg: String) extends ErrorCode
  case class MyCaseClass(fieldA: ErrorCode, fieldB: String)

  sealed trait Status:
    def code: Int
  case class StatusOk(oF: Int) extends Status {
    def code = 200
  }
  case class StatusBadRequest(bF: Int) extends Status {
    def code = 400
  }
  case object StatusInternalError extends Status {
    def code = 500
  }
  case class StatusResponse(status: Status)
  case class LeafOnly(leaf: StatusBadRequest)

  sealed trait WithNonCaseLeaf
  final class NonCaseLeaf(val y: Int) extends WithNonCaseLeaf
  case class NonCaseLeafHolder(leaf: NonCaseLeaf)

  sealed trait SealedVariant
  case object VariantA extends SealedVariant
  case object VariantB extends SealedVariant
  case object VariantC extends SealedVariant
  case class SealedVariantContainer(v: SealedVariant)

  sealed trait NotAllSealedVariant
  case object NotAllSealedVariantA extends NotAllSealedVariant
  case class NotAllSealedVariantB(innerField: Int) extends NotAllSealedVariant

  enum ColorEnum:
    case Green, Pink
  case class Response(color: ColorEnum, description: String)

  enum RichColorEnum(val code: Int):
    case Cyan extends RichColorEnum(3)
    case Magenta extends RichColorEnum(18)
  case class RichColorResponse(color: RichColorEnum)

  enum NotAlphabetical:
    case Xyz
    case Fgh

  enum Entity:
    case Person(first: String, age: Int)
    case Business(address: String)

  sealed trait Animal
  sealed trait Rodent extends Animal
  case class Hamster(name: String) extends Rodent
  case class Dog(name: String) extends Animal

  // Each pair is accessed first through a different side.
  case class Ping(pong: Option[Pong]) derives Pickler
  case class Pong(pings: List[Ping]) derives Pickler
  case class Tick(tock: Option[Tock]) derives Pickler
  case class Tock(ticks: List[Tick]) derives Pickler

  case class DerivedBox[A](a: A) derives Pickler

  case class PrivateConstructor private (a: Int)
  object PrivateConstructor {
    def of(a: Int): PrivateConstructor = PrivateConstructor(a)
    given Pickler[PrivateConstructor] = Pickler.derived
  }

  case class Tree(value: Int, children: List[Tree])
  case class MutualA(b: Option[MutualB], id: Int)
  case class MutualB(a: Option[MutualA], id: Int)

  sealed trait Node
  case class Edge(id: Long, source: Node) extends Node
  case class SimpleNode(id: Long) extends Node

  type Id = UUID
  type Statuses = List[Status]
  case class WithAliases(a: Id, b: UUID, statuses: Statuses, status: Status)
  case class Boxed[T](value: T)
  case class BoxedHolder(boxed: Boxed[InnerClass])
  case class TwoCodecs(a: FlatClass, b: InnerClass)

  case class Order(id: Int, customer: CustomerRef) derives Pickler
  case class CustomerRef(id: Int, orders: List[Order])
  object CustomerRef {
    given Pickler[CustomerRef] = Pickler.fromSchemaAndCodec(Schema.schemaForInt.as[CustomerRef], idOnly)
    private val idOnly: JsonValueCodec[CustomerRef] = new JsonValueCodec[CustomerRef] {
      private val int = Pickler.derived[Int].codec
      def nullValue: CustomerRef = null
      def decodeValue(in: JsonReader, default: CustomerRef): CustomerRef = CustomerRef(int.decodeValue(in, 0), Nil)
      def encodeValue(x: CustomerRef, out: JsonWriter): Unit = int.encodeValue(x.id, out)
    }
  }

  case class PolyRec[A](a: A, next: Option[PolyRec[List[A]]])
  object PolyRec {
    given Pickler[PolyRec[Int]] = Pickler.fromSchemaAndCodec(Schema.schemaForInt.as[PolyRec[Int]], intOnly)
    private val intOnly: JsonValueCodec[PolyRec[Int]] = new JsonValueCodec[PolyRec[Int]] {
      private val int = Pickler.derived[Int].codec
      def nullValue: PolyRec[Int] = null
      def decodeValue(in: JsonReader, default: PolyRec[Int]): PolyRec[Int] = PolyRec(int.decodeValue(in, 0), None)
      def encodeValue(x: PolyRec[Int], out: JsonWriter): Unit = int.encodeValue(x.a, out)
    }
  }
  case class PolyBox(rec: PolyRec[Int]) derives Pickler
  case class PolyHolder(box: PolyBox)

  /** Writes the boxed value only. */
  def unboxed[T](codec: JsonValueCodec[T]): JsonValueCodec[Boxed[T]] = new JsonValueCodec[Boxed[T]] {
    def nullValue: Boxed[T] = null
    def decodeValue(in: JsonReader, default: Boxed[T]): Boxed[T] = Boxed(codec.decodeValue(in, codec.nullValue))
    def encodeValue(x: Boxed[T], out: JsonWriter): Unit = codec.encodeValue(x.value, out)
  }
}
