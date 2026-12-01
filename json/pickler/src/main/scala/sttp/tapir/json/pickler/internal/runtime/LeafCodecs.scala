package sttp.tapir.json.pickler.internal.runtime

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}

import java.math.{BigDecimal => JBigDecimal, BigInteger => JBigInteger}
import java.time.format.DateTimeFormatter
import java.time.{OffsetDateTime, ZonedDateTime}

/** Codecs for leaf types that tapir has a `Schema` for but `JsonCodecMaker` does not derive on its own, or writes differently.
  *
  * The derivation macro puts these into scope (as `implicit lazy val`s in the generated block) whenever the type graph contains one of the
  * types, so that jsoniter picks them up through its ordinary implicit lookup.
  */
object LeafCodecs {

  val javaBigDecimal: JsonValueCodec[JBigDecimal] = new JsonValueCodec[JBigDecimal] {
    def nullValue: JBigDecimal = null
    def decodeValue(in: JsonReader, default: JBigDecimal): JBigDecimal = {
      val d = in.readBigDecimal(null)
      if (d eq null) default else d.bigDecimal
    }
    def encodeValue(x: JBigDecimal, out: JsonWriter): Unit = out.writeVal(BigDecimal(x))
  }

  val javaBigInteger: JsonValueCodec[JBigInteger] = new JsonValueCodec[JBigInteger] {
    def nullValue: JBigInteger = null
    def decodeValue(in: JsonReader, default: JBigInteger): JBigInteger = {
      val i = in.readBigInt(null)
      if (i eq null) default else i.bigInteger
    }
    def encodeValue(x: JBigInteger, out: JsonWriter): Unit = out.writeVal(BigInt(x))
  }

  // jsoniter's own codecs omit zero seconds, which RFC 3339 date-times (tapir's `SDateTime`) require.

  val offsetDateTime: JsonValueCodec[OffsetDateTime] = new JsonValueCodec[OffsetDateTime] {
    def nullValue: OffsetDateTime = null
    def decodeValue(in: JsonReader, default: OffsetDateTime): OffsetDateTime = in.readOffsetDateTime(default)
    def encodeValue(x: OffsetDateTime, out: JsonWriter): Unit = out.writeVal(DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(x))
  }

  // With a region zone, writes e.g. `+01:00[Europe/Paris]`, which is not RFC 3339; tapir core's codecs and circe do the same.
  val zonedDateTime: JsonValueCodec[ZonedDateTime] = new JsonValueCodec[ZonedDateTime] {
    def nullValue: ZonedDateTime = null
    def decodeValue(in: JsonReader, default: ZonedDateTime): ZonedDateTime = in.readZonedDateTime(default)
    def encodeValue(x: ZonedDateTime, out: JsonWriter): Unit = out.writeVal(DateTimeFormatter.ISO_ZONED_DATE_TIME.format(x))
  }
}
