package sttp.tapir.json.pickler

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.DecodeResult.Value

import java.time.{ZoneId, ZoneOffset, ZonedDateTime}

/** JVM only: region zones need the time-zone database, which the Scala.js tests don't include. */
class ZonedDateTimeCodecTest extends AnyFlatSpec with Matchers {
  private val codec = Pickler.derived[ZonedDateTime].toCodec
  private val paris = ZonedDateTime.of(2024, 1, 1, 10, 0, 0, 0, ZoneId.of("Europe/Paris"))

  it should "write a region zone as an RFC 3339 offset" in {
    codec.encode(paris) shouldBe "\"2024-01-01T10:00:00+01:00\""
  }

  it should "read a date-time with or without a region zone" in {
    codec.decode("\"2024-01-01T10:00:00+01:00[Europe/Paris]\"") shouldBe Value(paris)
    codec.decode("\"2024-01-01T10:00:00+01:00\"") shouldBe Value(paris.withZoneSameInstant(ZoneOffset.ofHours(1)))
  }
}
