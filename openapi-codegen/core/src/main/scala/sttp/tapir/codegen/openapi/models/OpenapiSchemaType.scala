package sttp.tapir.codegen.openapi.models

import io.circe.{Json, JsonNumber}
import sttp.tapir.codegen.openapi.models.OpenapiModels.OpenapiDocument

import scala.collection.mutable

object NameValidation {
  val validName = """[a-zA-Z_$][a-zA-Z0-9._$-]*"""
  // the keys openapi allows in the components section - cf https://swagger.io/specification/#components-object
  val validComponentKey = """[a-zA-Z0-9._-]+"""
  // Schema refs have stricter validation, since used directly as types; parameters, headers etc are only ever looked up by key
  val validRef = s"""#/components/(schemas/$validName|(?!schemas)[a-zA-Z]+/$validComponentKey)"""
}
import NameValidation._

sealed trait OpenapiSchemaType {
  def nullable: Boolean
}

object OpenapiSchemaType {
  sealed trait OpenapiSchemaMixedType extends OpenapiSchemaType
  sealed trait OpenapiSchemaSimpleType extends OpenapiSchemaType

  // https://swagger.io/specification/v3/#discriminator-object
  case class Discriminator(
      propertyName: String,
      mapping: Option[Map[String, String]] = None
  )
  // https://swagger.io/docs/specification/data-models/oneof-anyof-allof-not/
  case class OpenapiSchemaOneOf(
      types: Seq[OpenapiSchemaSimpleType],
      discriminator: Option[Discriminator] = None
  ) extends OpenapiSchemaMixedType {
    val nullable: Boolean = false
  }

  case class OpenapiSchemaAnyOf(
      types: Seq[OpenapiSchemaSimpleType]
  ) extends OpenapiSchemaMixedType {
    val nullable: Boolean = false
  }

  case class OpenapiSchemaAllOf(
      types: Seq[OpenapiSchemaType]
  ) extends OpenapiSchemaMixedType {
    val nullable: Boolean = false
  }

  case class OpenapiSchemaNot(
      `type`: OpenapiSchemaType
  ) extends OpenapiSchemaType {
    val nullable: Boolean = false
  }

  // https://swagger.io/docs/specification/data-models/data-types/#numbers
  case class NumericRestrictions(
      min: Option[JsonNumber] = None,
      max: Option[JsonNumber] = None,
      exclusiveMinimum: Option[Boolean] = None,
      exclusiveMaximum: Option[Boolean] = None,
      multipleOf: Option[JsonNumber] = None
  ) {
    def hasRestriction: Boolean = min.isDefined || max.isDefined || multipleOf.isDefined
  }
  sealed trait OpenapiSchemaNumericType extends OpenapiSchemaSimpleType {
    def restrictions: NumericRestrictions
    def scalaType: String
  }

  case class OpenapiSchemaDouble(
      nullable: Boolean,
      restrictions: NumericRestrictions
  ) extends OpenapiSchemaNumericType { def scalaType: String = "Double" }
  case class OpenapiSchemaFloat(
      nullable: Boolean,
      restrictions: NumericRestrictions
  ) extends OpenapiSchemaNumericType { def scalaType: String = "Float" }
  case class OpenapiSchemaLong(
      nullable: Boolean,
      restrictions: NumericRestrictions
  ) extends OpenapiSchemaNumericType { def scalaType: String = "Long" }
  case class OpenapiSchemaInt(
      nullable: Boolean,
      restrictions: NumericRestrictions
  ) extends OpenapiSchemaNumericType { def scalaType: String = "Int" }

  // https://swagger.io/docs/specification/data-models/data-types/#string
  // no minLength/maxLength, pattern support on 'formatted' subtypes.
  sealed trait OpenapiSchemaStringType extends OpenapiSchemaSimpleType {
    def disambiguationSuffix: String
  }

  case class OpenapiSchemaString(
      nullable: Boolean,
      pattern: Option[String] = None,
      minLength: Option[Int] = None,
      maxLength: Option[Int] = None
  ) extends OpenapiSchemaStringType {
    def hasRestriction: Boolean = pattern.isDefined || minLength.isDefined || maxLength.isDefined
    def disambiguationSuffix: String = "String"
  }
  case class OpenapiSchemaDate(
      nullable: Boolean
  ) extends OpenapiSchemaStringType {
    def disambiguationSuffix: String = "Date"
  }
  case class OpenapiSchemaDateTime(
      nullable: Boolean
  ) extends OpenapiSchemaStringType {
    def disambiguationSuffix: String = "DateTime"
  }
  case class OpenapiSchemaDuration(
      nullable: Boolean
  ) extends OpenapiSchemaStringType {
    def disambiguationSuffix: String = "Duration"
  }
  case class OpenapiSchemaByte(
      nullable: Boolean
  ) extends OpenapiSchemaStringType {
    def disambiguationSuffix: String = "Bin"
  }
  case class OpenapiSchemaBinary(
      nullable: Boolean
  ) extends OpenapiSchemaStringType {
    def disambiguationSuffix: String = "Bin"
  }
  case class OpenapiSchemaUUID(
      nullable: Boolean
  ) extends OpenapiSchemaStringType {
    def disambiguationSuffix: String = "UUID"
  }

  case class OpenapiSchemaBoolean(
      nullable: Boolean
  ) extends OpenapiSchemaSimpleType

  object OpenapiSchemaRef {
    // `nullable` cannot be declared alongside a `$ref` in an openapi document. It is only set for references which stand in for a schema
    // that was declared inline (see InlineSchemaHoister), where the nullability of the declaration applies to the place it was declared.
    def nullableInline(name: String, nullable: Boolean): OpenapiSchemaRef =
      new OpenapiSchemaRef(name, nullable = nullable)
    def apply(name: String): OpenapiSchemaRef = new OpenapiSchemaRef(name, false)
  }

  case class OpenapiSchemaRef private (
      name: String,
      nullable: Boolean
  ) extends OpenapiSchemaSimpleType {
    def isSchema: Boolean = name.startsWith("#/components/schemas/")
    def stripped: String = name.stripPrefix("#/components/schemas/")
    def maybeResolved(doc: OpenapiDocument): Option[OpenapiAnnotatedSchema] =
      doc.components
        .flatMap(_.annotatedSchemas.get(stripped))
        .flatMap { f =>
          f.`type` match {
            // the default closest to the ref wins
            case r: OpenapiSchemaRef => r.maybeResolved(doc).map(res => res.copy(default = f.default.orElse(res.default)))
            case _                   => Some(f)
          }
        }
  }

  object AnyType extends Enumeration {
    val Any, Object, Array = Value
    type AnyType = Value
    def toCirceTpe(t: AnyType): String = t match {
      case AnyType.Any    => "io.circe.Json"
      case AnyType.Object => "io.circe.JsonObject"
      case AnyType.Array  => "Vector[io.circe.Json]"
    }
  }
  case class OpenapiSchemaAny(
      nullable: Boolean,
      tpe: AnyType.AnyType
  ) extends OpenapiSchemaSimpleType

  case class OpenapiSchemaConstantString(
      value: String
  ) extends OpenapiSchemaType {
    val nullable = false
  }

  // Can't currently support non-string enum types although that should apparently be legal (see https://json-schema.org/draft/2020-12/json-schema-validation.html#enum)
  case class OpenapiSchemaEnum(
      `type`: String,
      items: Seq[OpenapiSchemaConstantString],
      nullable: Boolean
  ) extends OpenapiSchemaType

  case class ArrayRestrictions(minItems: Option[Int] = None, maxItems: Option[Int] = None, uniqueItems: Option[Boolean] = None) {
    // We exclude 'uniqueItems' from this check because we don't use it to construct a validator -- rather, it results in us defining a Set instead of a Seq
    def hasRestriction: Boolean = minItems.isDefined || maxItems.isDefined
  }
  case class OpenapiSchemaArray(
      items: OpenapiSchemaType,
      nullable: Boolean,
      xml: Option[OpenapiXml.XmlArrayConfiguration] = None,
      restrictions: ArrayRestrictions = ArrayRestrictions()
  ) extends OpenapiSchemaType

  case class AccessRestrictions(
      readOnly: Option[Boolean] = None,
      writeOnly: Option[Boolean] = None
  )
  case class OpenapiAnnotatedSchema(
      `type`: OpenapiSchemaType,
      default: Option[Json],
      restrictions: AccessRestrictions = AccessRestrictions()
  )
  case class ObjectRestrictions(
      minProperties: Option[Int] = None,
      maxProperties: Option[Int] = None
  ) {
    def hasRestriction: Boolean = minProperties.isDefined || maxProperties.isDefined
  }
  // no readOnly/writeOnly, minProperties/maxProperties support
  case class OpenapiSchemaObject(
      properties: mutable.LinkedHashMap[String, OpenapiAnnotatedSchema],
      required: Seq[String],
      nullable: Boolean,
      xml: Option[OpenapiXml.XmlObjectConfiguration] = None
  ) extends OpenapiSchemaType

  // no readOnly/writeOnly support
  case class OpenapiSchemaMap(
      items: OpenapiSchemaType,
      nullable: Boolean,
      restrictions: ObjectRestrictions = ObjectRestrictions()
  ) extends OpenapiSchemaType

  // ///////////////////////////////////////////////////////
  // decoders
  // //////////////////////////////////////////////////////

  import io.circe._
  import cats.implicits._

  implicit val OpenapiSchemaRefDecoder: Decoder[OpenapiSchemaRef] = { (c: HCursor) =>
    for {
      r <- c.downField("$ref").as[String]
      _ <- Right(r).ensure(DecodingFailure(s"Ref $r does not match expected regex!", c.history))(_.matches(validRef))
    } yield {
      OpenapiSchemaRef(r)
    }
  }

  def typeAndNullable(c: HCursor): Decoder.Result[(String, Boolean)] = {
    val typeField = c.downField("type")
    for {
      tf <- typeField.as[String].map(Seq(_)).orElse(typeField.as[Seq[String]])
      typeAndNullability <- tf match {
        case Seq(t)                                       => Right(t -> false)
        case seq if seq.size == 2 && seq.contains("null") => Right(seq.find(_ != "null").getOrElse("null") -> true)
        case _ => Left(DecodingFailure("Type lists are only supported for lists of length two where one type is 'null'", c.history))
      }
      nb <- c.downField("nullable").as[Option[Boolean]]
    } yield (typeAndNullability._1, typeAndNullability._2 || nb.contains(true))
  }

  implicit val OpenapiSchemaBooleanDecoder: Decoder[OpenapiSchemaBoolean] = { (c: HCursor) =>
    for {
      p <- typeAndNullable(c).ensure(DecodingFailure("Given type is not boolean!", c.history))(_._1 == "boolean")
    } yield {
      OpenapiSchemaBoolean(p._2)
    }
  }

  implicit val OpenapiSchemaStringTypeDecoder: Decoder[OpenapiSchemaStringType] = { (c: HCursor) =>
    for {
      p <- typeAndNullable(c).ensure(DecodingFailure("Given type is not string!", c.history))(_._1 == "string")
      f <- c.downField("format").as[Option[String]]
      pattern <- c.downField("pattern").as[Option[String]]
      min <- c.downField("minLength").as[Option[Int]]
      max <- c.downField("maxLength").as[Option[Int]]
    } yield {
      f.fold[OpenapiSchemaStringType](
        OpenapiSchemaString(p._2, pattern, min, max)
      ) {
        case "date"      => OpenapiSchemaDate(p._2)
        case "date-time" => OpenapiSchemaDateTime(p._2)
        case "duration"  => OpenapiSchemaDuration(p._2)
        case "byte"      => OpenapiSchemaByte(p._2)
        case "binary"    => OpenapiSchemaBinary(p._2)
        case "uuid"      => OpenapiSchemaUUID(p._2)
        case _           => OpenapiSchemaString(p._2, pattern, min, max)
      }
    }
  }

  private def getLimitAndExclusive(
      c: HCursor,
      limitName: String,
      exclusiveFieldName: String
  ): Decoder.Result[(Option[JsonNumber], Option[Boolean])] =
    c.downField(exclusiveFieldName).focus match {
      case None =>
        c.downField(limitName).as[Option[JsonNumber]].map(_ -> Option.empty[Boolean])
      case Some(b) if b.isBoolean =>
        c.downField(limitName).as[Option[JsonNumber]].map(_ -> b.asBoolean)
      case Some(s) if s.isNumber =>
        if (c.downField(limitName).focus.isDefined)
          Left(
            DecodingFailure(
              s"Specifying a numeric value for $exclusiveFieldName is incompatible with providing $limitName (openapi >=3.1 syntax)",
              c.history
            )
          )
        else Right(s.asNumber -> Some(true))
      case _ => Left(DecodingFailure(s"Expected boolean or number for $exclusiveFieldName", c.history))
    }

  implicit val OpenapiSchemaNumericTypeDecoder: Decoder[OpenapiSchemaNumericType] = { (c: HCursor) =>
    for {
      p <- typeAndNullable(c)
        .ensure(DecodingFailure("Given type is not number/integer!", c.history))(v => v._1 == "number" || v._1 == "integer")
      (t, nb) = p
      f <- c.downField("format").as[Option[String]]
      mins <- getLimitAndExclusive(c, "minimum", "exclusiveMinimum")
      (min, exclusiveMinimum) = mins
      maxs <- getLimitAndExclusive(c, "maximum", "exclusiveMaximum")
      (max, exclusiveMaximum) = maxs
      multipleOf <- c.downField("multipleOf").as[Option[JsonNumber]]
      restrictions = NumericRestrictions(min, max, exclusiveMinimum, exclusiveMaximum, multipleOf)
    } yield {
      if (t == "number") {
        f.fold[OpenapiSchemaNumericType](
          OpenapiSchemaDouble(nb, restrictions)
        ) {
          case "int64"  => OpenapiSchemaLong(nb, restrictions)
          case "int32"  => OpenapiSchemaInt(nb, restrictions)
          case "float"  => OpenapiSchemaFloat(nb, restrictions)
          case "double" => OpenapiSchemaDouble(nb, restrictions)
          case _        => OpenapiSchemaDouble(nb, restrictions)
        }
      } else {
        f.fold[OpenapiSchemaNumericType](
          OpenapiSchemaInt(nb, restrictions)
        ) {
          case "int64" => OpenapiSchemaLong(nb, restrictions)
          case "int32" => OpenapiSchemaInt(nb, restrictions)
          case _       => OpenapiSchemaInt(nb, restrictions)
        }
      }
    }
  }

  implicit val OpenapiSchemaSimpleTypeDecoder: Decoder[OpenapiSchemaSimpleType] =
    List[Decoder[OpenapiSchemaSimpleType]](
      Decoder[OpenapiSchemaRef].widen,
      Decoder[OpenapiSchemaBoolean].widen,
      Decoder[OpenapiSchemaStringType].widen,
      Decoder[OpenapiSchemaNumericType].widen
    ).reduceLeft(_ or _)

  implicit val DiscriminatorDecoder: Decoder[Discriminator] = { (c: HCursor) =>
    for {
      propertyName <- c.downField("propertyName").as[String]
      mapping <- c.downField("mapping").as[Option[Map[String, String]]]
    } yield Discriminator(propertyName, mapping)
  }

  implicit val OpenapiSchemaOneOfDecoder: Decoder[OpenapiSchemaOneOf] = { (c: HCursor) =>
    for {
      variants <- c.downField("oneOf").as[Seq[OpenapiSchemaSimpleType]]
      discriminator <- c.downField("discriminator").as[Option[Discriminator]]
    } yield {
      OpenapiSchemaOneOf(variants, discriminator)
    }
  }

  implicit val OpenapiSchemaAllOfDecoder: Decoder[OpenapiSchemaAllOf] = { (c: HCursor) =>
    for {
      d <- c.downField("allOf").as[Seq[OpenapiSchemaType]]
    } yield {
      OpenapiSchemaAllOf(d)
    }
  }

  implicit val OpenapiSchemaAnyOfDecoder: Decoder[OpenapiSchemaAnyOf] = { (c: HCursor) =>
    for {
      d <- c.downField("anyOf").as[Seq[OpenapiSchemaSimpleType]]
    } yield {
      OpenapiSchemaAnyOf(d)
    }
  }

  implicit val OpenapiSchemaMixedTypeDecoder: Decoder[OpenapiSchemaMixedType] = {
    List[Decoder[OpenapiSchemaMixedType]](
      Decoder[OpenapiSchemaOneOf].widen,
      Decoder[OpenapiSchemaAnyOf].widen,
      Decoder[OpenapiSchemaAllOf].widen
    ).reduceLeft(_ or _)
  }

  implicit val OpenapiSchemaNotDecoder: Decoder[OpenapiSchemaNot] = { (c: HCursor) =>
    for {
      d <- c.downField("not").as[OpenapiSchemaType]
    } yield {
      OpenapiSchemaNot(d)
    }
  }

  implicit val OpenapiSchemaConstantDecoder: Decoder[OpenapiSchemaConstantString] =
    Decoder.decodeString.map(OpenapiSchemaConstantString.apply)

  implicit val OpenapiSchemaEnumDecoder: Decoder[OpenapiSchemaEnum] = { (c: HCursor) =>
    for {
      p <- typeAndNullable(c)
      (tpe, nb) = p
      _ <- Either.cond(tpe == "string", (), DecodingFailure("only string enums are supported", c.history))
      items <- c.downField("enum").as[Seq[OpenapiSchemaConstantString]]
    } yield OpenapiSchemaEnum(tpe, items, nb)
  }

  implicit val OpenapiAnnotatedSchemaDecoder: Decoder[OpenapiAnnotatedSchema] = { (c: HCursor) =>
    for {
      schemaType <- c.as[OpenapiSchemaType]
      maybeDefault <- c.downField("default").as[Option[Json]]
      readOnly <- c.downField("readOnly").as[Option[Boolean]]
      writeOnly <- c.downField("writeOnly").as[Option[Boolean]]
    } yield OpenapiAnnotatedSchema(schemaType, maybeDefault, AccessRestrictions(readOnly, writeOnly))
  }
  implicit val OpenapiSchemaObjectDecoder: Decoder[OpenapiSchemaObject] = { (c: HCursor) =>
    for {
      p <- typeAndNullable(c).ensure(DecodingFailure("Given type is not object!", c.history))(_._1 == "object")
      fields <- c
        .downField("properties")
        .as[mutable.LinkedHashMap[String, OpenapiAnnotatedSchema]]
      r <- c.downField("required").as[Option[Seq[String]]]
      (_, nb) = p
    } yield {
      OpenapiSchemaObject(fields, r.getOrElse(Seq.empty), nb)
    }
  }

  implicit val OpenapiSchemaMapDecoder: Decoder[OpenapiSchemaMap] = { (c: HCursor) =>
    for {
      p <- typeAndNullable(c).ensure(DecodingFailure("Given type is not object!", c.history))(_._1 == "object")
      t <- c.downField("additionalProperties").as[OpenapiSchemaType]
      mi <- c.downField("minProperties").as[Option[Int]]
      ma <- c.downField("maxProperties").as[Option[Int]]
      (_, nb) = p
    } yield {
      OpenapiSchemaMap(t, nb, ObjectRestrictions(mi, ma))
    }
  }

  implicit val xmlArrayConfigurationDecoder: Decoder[OpenapiXml.XmlArrayConfiguration] = { (c: HCursor) =>
    for {
      name <- c.downField("name").as[Option[String]]
      wrapped <- c.downField("wrapped").as[Option[Boolean]]
    } yield OpenapiXml.XmlArrayConfiguration(name, wrapped, None)
  }

  implicit val OpenapiSchemaArrayDecoder: Decoder[OpenapiSchemaArray] = { (c: HCursor) =>
    for {
      p <- typeAndNullable(c).ensure(DecodingFailure("Given type is not array!", c.history))(v => v._1 == "array" || v._1 == "object")
      f <- c.downField("items").as[OpenapiSchemaType]
      xmlItemName <- c.downField("items").downField("xml").downField("name").as[Option[String]]
      (_, nb) = p
      xmlArray <- c.downField("xml").as[Option[OpenapiXml.XmlArrayConfiguration]]
      xml = xmlArray match {
        case Some(some) => Some(some.copy(itemName = xmlItemName))
        case None       => xmlItemName.map(n => OpenapiXml.XmlArrayConfiguration(itemName = Some(n)))
      }
      minItems <- c.downField("minItems").as[Option[Int]]
      maxItems <- c.downField("maxItems").as[Option[Int]]
      uniqueItems <- c.downField("uniqueItems").as[Option[Boolean]]
      restrictions = ArrayRestrictions(minItems, maxItems, uniqueItems)
    } yield {
      OpenapiSchemaArray(f, nb, xml, restrictions)
    }
  }

  implicit val OpenapiSchemaAnyDecoder: Decoder[OpenapiSchemaAny] = { (c: HCursor) =>
    // this is the last decoder tried in OpenapiSchemaTypeDecoder, so its error is the one reported to the user
    val typeAndNb =
      if (c.downField("type").succeeded) typeAndNullable(c).map { case (t, nb) => (Option(t), nb) }
      else c.downField("nullable").as[Option[Boolean]].map(nb => (Option.empty[String], nb.contains(true)))
    for {
      tnb <- typeAndNb
      p <- tnb._1 match {
        case None           => Right(AnyType.Any)
        case Some("object") => Right(AnyType.Object)
        case Some("array")  => Right(AnyType.Array)
        case Some(t)        => Left(DecodingFailure(s"Fell back to any type; type $t is not handled", c.history))
      }
    } yield OpenapiSchemaAny(tnb._2, p)
  }

  implicit lazy val OpenapiSchemaTypeDecoder: Decoder[OpenapiSchemaType] =
    List[Decoder[OpenapiSchemaType]](
      Decoder[OpenapiSchemaEnum].widen,
      Decoder[OpenapiSchemaSimpleType].widen,
      Decoder[OpenapiSchemaMixedType].widen,
      Decoder[OpenapiSchemaNot].widen,
      Decoder[OpenapiSchemaMap].widen,
      Decoder[OpenapiSchemaObject].widen,
      Decoder[OpenapiSchemaArray].widen,
      Decoder[OpenapiSchemaAny].widen
    ).reduceLeft(_ or _)
}
