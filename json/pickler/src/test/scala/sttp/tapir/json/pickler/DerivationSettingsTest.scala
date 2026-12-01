package sttp.tapir.json.pickler

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.json.pickler.internal.compiletime.DerivationSettings

import scala.concurrent.duration.*

class DerivationSettingsTest extends AnyFlatSpec with Matchers {
  private def timeout(value: String) = DerivationSettings.timeout(List("timeout" -> value))

  it should "parse the timeout setting" in {
    timeout("120") shouldBe Right(120.seconds)
    timeout("1.5") shouldBe Right(1500.millis)
    timeout("30s") shouldBe Right(30.seconds)
    timeout("2 minutes") shouldBe Right(2.minutes)
    all(List("0", "Inf", "10000000000", "soon", "").map(timeout)) shouldBe a[Left[?, ?]]
  }

  it should "explain an invalid setting" in {
    timeout("soon") shouldBe Left("timeout: expected a positive number of seconds or a duration such as 30s, got 'soon'")
    DerivationSettings.logDerivation(List("logDerivation" -> "yes")) shouldBe Left("logDerivation: expected true or false, got 'yes'")
  }

  it should "use the defaults when a setting is absent" in {
    DerivationSettings.timeout(Nil) shouldBe Right(DerivationSettings.DefaultTimeout)
    DerivationSettings.logDerivation(Nil) shouldBe Right(false)
  }

  it should "use the last value of a repeated setting" in {
    DerivationSettings.timeout(List("timeout" -> "soon", "timeout" -> "10")) shouldBe Right(10.seconds)
    DerivationSettings.logDerivation(List("logDerivation" -> "false", "logDerivation" -> "true")) shouldBe Right(true)
  }

  it should "find unknown settings in the namespace only" in {
    val settings = DerivationSettings.inNamespace(
      List("tapirPickler.timeout=10", "tapirPickler.logDerivaton=true", "tapirPickler.verbose", "other.x=1", "tapirPicklerX.y=2"),
      "tapirPickler"
    )
    settings shouldBe List("timeout" -> "10", "logDerivaton" -> "true", "verbose" -> "")
    DerivationSettings.unknown(settings) shouldBe List("logDerivaton", "verbose")
  }
}
