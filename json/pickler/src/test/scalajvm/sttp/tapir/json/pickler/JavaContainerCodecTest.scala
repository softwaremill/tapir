package sttp.tapir.json.pickler

import com.github.plokhotnyuk.jsoniter_scala.core.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.DecodeResult.Value
import sttp.tapir.SchemaType.{SArray, SProduct}

import scala.compiletime.testing.typeCheckErrors
import scala.jdk.CollectionConverters.*

/** JVM only: on Scala.js, Java containers are not taken apart structurally, and fail as any other type without a Schema. */
class JavaContainerCodecTest extends AnyFlatSpec with Matchers {
  import JavaContainerCodecTest.*
  import EdgeFixtures.*

  it should "be rejected, as jsoniter-scala has no codec for them" in {
    val errors = List(
      typeCheckErrors("Pickler.derived[JavaOptional]"),
      typeCheckErrors("Pickler.derived[JavaList]"),
      typeCheckErrors("Pickler.derived[JavaMap]")
    )
    all(errors.map(_.map(_.message).mkString)) should include("jsoniter-scala has no codec for it")
  }

  it should "be rejected when nested in an Option" in {
    typeCheckErrors("Pickler.derived[OptionalOptional]").map(_.message).mkString should include(
      "(at OptionalOptional.a): jsoniter-scala has no codec for it"
    )
  }

  it should "use a given JsonValueCodec for a Java container, documenting it structurally" in {
    given JsonValueCodec[java.util.List[Int]] = javaIntList
    val pickler = Pickler.derived[WithJavaList]
    val value = WithJavaList(java.util.List.of(1, 2))
    pickler.toCodec.encode(value) shouldBe """{"a":[1,2]}"""
    pickler.toCodec.decode("""{"a":[1,2]}""") shouldBe Value(value)
    pickler.schema.schemaType.asInstanceOf[SProduct[WithJavaList]].fields.head.schema.schemaType shouldBe a[SArray[?, ?]]
  }
}

object JavaContainerCodecTest {
  case class WithJavaList(a: java.util.List[Int])

  val javaIntList: JsonValueCodec[java.util.List[Int]] = new JsonValueCodec[java.util.List[Int]] {
    private val scalaList = Pickler.derived[List[Int]].codec
    def nullValue: java.util.List[Int] = null
    def decodeValue(in: JsonReader, default: java.util.List[Int]): java.util.List[Int] = scalaList.decodeValue(in, Nil).asJava
    def encodeValue(x: java.util.List[Int], out: JsonWriter): Unit = scalaList.encodeValue(x.asScala.toList, out)
  }
}
