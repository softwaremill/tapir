package sttp.tapir.codegen.endpoints

import sttp.tapir.codegen.util.NameHelpers
import sttp.tapir.codegen.util.NameHelpers.indent
import sttp.tapir.codegen.json.JsonSerdeLib
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType.OpenapiSchemaEnum

object EnumGenerator {

  // Uses enumeratum for scala 2, but generates scala 3 enums instead where it can
  private[codegen] def generateEnum(
      name: String,
      obj: OpenapiSchemaEnum,
      targetScala3: Boolean,
      queryParamRefs: Set[String],
      jsonSerdeLib: JsonSerdeLib.JsonSerdeLib,
      jsonParamRefs: Set[String],
      alwaysGenerateParamSupport: Boolean
  ): Seq[String] = {
    // Enum values come from the (untrusted) OpenAPI document and are emitted as Scala identifiers; the shared helper
    // backtick-quotes them and rejects values that cannot be safely quoted. See GHSA-gpcc-36pq-8qxr.
    def maybeEscaped(s: String) = NameHelpers.safeEnumMemberName(s)
    val className = NameHelpers.formatClassName(name)
    val supportSuffix = NameHelpers.addName("", name)
    if (targetScala3) {
      val maybeCompanion =
        if (alwaysGenerateParamSupport || queryParamRefs.contains(name)) {
          def helperImpls =
            s"""  given enumCodecSupport$supportSuffix: ExtraParamSupport[$className] =
               |    extraCodecSupport[$className]""".stripMargin
          s"""
             |object $className {
             |$helperImpls
             |}""".stripMargin
        } else ""
      val maybeCodecExtensions = jsonSerdeLib match {
        case _ if !alwaysGenerateParamSupport && !jsonParamRefs.contains(name) && !queryParamRefs.contains(name) =>
          ""
        case _ if !alwaysGenerateParamSupport && !jsonParamRefs.contains(name) =>
          " derives enumextensions.EnumMirror"
        case JsonSerdeLib.Circe if !alwaysGenerateParamSupport && !queryParamRefs.contains(name) =>
          " derives org.latestbit.circe.adt.codec.JsonTaggedAdt.PureCodec"
        case JsonSerdeLib.Circe =>
          " derives org.latestbit.circe.adt.codec.JsonTaggedAdt.PureCodec, enumextensions.EnumMirror"
        case JsonSerdeLib.Jsoniter if !alwaysGenerateParamSupport && !queryParamRefs.contains(name) =>
          ""
        case JsonSerdeLib.Jsoniter =>
          " derives enumextensions.EnumMirror"
        case JsonSerdeLib.Zio if !alwaysGenerateParamSupport && !queryParamRefs.contains(name) =>
          " derives zio.json.JsonCodec"
        case JsonSerdeLib.Zio =>
          " derives zio.json.JsonCodec, enumextensions.EnumMirror"
      }
      s"""$maybeCompanion
         |enum $className$maybeCodecExtensions {
         |  case ${obj.items.map(i => maybeEscaped(i.value)).mkString(", ")}
         |}""".stripMargin :: Nil
    } else {
      val members = obj.items.map { i => s"case object ${maybeEscaped(i.value)} extends $className" }
      val maybeCodecExtension = jsonSerdeLib match {
        case _ if !alwaysGenerateParamSupport && !jsonParamRefs.contains(name) && !queryParamRefs.contains(name) =>
          ""
        case JsonSerdeLib.Circe =>
          s" with enumeratum.CirceEnum[$className]"
        case JsonSerdeLib.Jsoniter | JsonSerdeLib.Zio =>
          ""
      }
      val maybeQueryCodecDefn =
        if (alwaysGenerateParamSupport || queryParamRefs.contains(name)) {
          s"""
               |  implicit val enumCodecSupport$supportSuffix: ExtraParamSupport[$className] =
               |    extraCodecSupport[$className]("${name}", ${className})""".stripMargin
        } else ""
      s"""
         |sealed trait $className extends enumeratum.EnumEntry
         |object $className extends enumeratum.Enum[$className]$maybeCodecExtension {
         |  val values = findValues
         |${indent(2)(members.mkString("\n"))}$maybeQueryCodecDefn
         |}""".stripMargin :: Nil
    }
  }

  def enumSerdeHelperDefn(targetScala3: Boolean): String = {
    if (targetScala3)
      """
        |def enumMap[E: enumextensions.EnumMirror]: Map[String, E] =
        |  Map.from(
        |    for e <- enumextensions.EnumMirror[E].values yield e.name.toUpperCase -> e
        |  )
        |case class EnumExtraParamSupport[T: enumextensions.EnumMirror](eMap: Map[String, T]) extends ExtraParamSupport[T] {
        |  // Case-insensitive mapping
        |  def decode(s: String): sttp.tapir.DecodeResult[T] =
        |    scala.util
        |      .Try(eMap(s.toUpperCase))
        |      .fold(
        |        _ =>
        |          sttp.tapir.DecodeResult.Error(
        |            s,
        |            new NoSuchElementException(
        |              s"Could not find value $s for enum ${enumextensions.EnumMirror[T].mirroredName}, available values: ${enumextensions.EnumMirror[T].values.mkString(", ")}"
        |            )
        |          ),
        |        sttp.tapir.DecodeResult.Value(_)
        |      )
        |  def encode(t: T): String = t.name
        |}
        |def extraCodecSupport[T: enumextensions.EnumMirror]: ExtraParamSupport[T] =
        |  EnumExtraParamSupport(enumMap[T](using enumextensions.EnumMirror[T]))
        |""".stripMargin
    else
      """
        |case class EnumExtraParamSupport[T <: enumeratum.EnumEntry](enumName: String, T: enumeratum.Enum[T]) extends ExtraParamSupport[T] {
        |  // Case-insensitive mapping
        |  def decode(s: String): sttp.tapir.DecodeResult[T] =
        |    scala.util.Try(T.upperCaseNameValuesToMap(s.toUpperCase))
        |      .fold(
        |        _ =>
        |          sttp.tapir.DecodeResult.Error(
        |            s,
        |            new NoSuchElementException(
        |              s"Could not find value $s for enum ${enumName}, available values: ${T.values.mkString(", ")}"
        |            )
        |          ),
        |        sttp.tapir.DecodeResult.Value(_)
        |      )
        |  def encode(t: T): String = t.entryName
        |}
        |def extraCodecSupport[T <: enumeratum.EnumEntry](enumName: String, T: enumeratum.Enum[T]): ExtraParamSupport[T] =
        |  EnumExtraParamSupport(enumName, T)
        |""".stripMargin
  }

}
