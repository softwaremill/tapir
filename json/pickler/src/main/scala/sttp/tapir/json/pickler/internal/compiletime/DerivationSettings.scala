package sttp.tapir.json.pickler.internal.compiletime

import scala.concurrent.duration.*
import scala.util.Try

/** Reads the `-Xmacro-settings:<namespace>.<key>=<value>` options:
  *   - `timeout`: the derivation timeout, in seconds or as a `Duration` string (`30s`, `2 minutes`);
  *   - `logDerivation`: `true` or `false`.
  *
  * An invalid value fails the compilation. The settings are read raw, not with `Environment.typedSettings`: that parses every library's
  * settings together and fails as a whole if any one of them is malformed.
  */
private[pickler] trait DerivationSettings { this: hearth.MacroCommons =>

  protected def derivationSettingsNamespace: String

  private lazy val settings: List[(String, String)] =
    DerivationSettings.inNamespace(Environment.XMacroSettings, derivationSettingsNamespace)

  private def orAbort[T](setting: Either[String, T]): T =
    setting.fold(error => Environment.reportErrorAndAbort(s"$derivationSettingsNamespace.$error"), identity)

  protected lazy val derivationTimeout: FiniteDuration = orAbort(DerivationSettings.timeout(settings))

  protected lazy val logDerivationSetting: Boolean = orAbort(DerivationSettings.logDerivation(settings))

  /** Keys in the namespace that are not settings, e.g. misspelled ones, which would otherwise be silently ignored. */
  protected lazy val unknownSettings: List[String] = DerivationSettings.unknown(settings)
}

private[pickler] object DerivationSettings {

  /** Hearth's own default (2s) fails large but legitimate derivations on a busy machine; runaway recursion is caught separately. */
  val DefaultTimeout: FiniteDuration = 60.seconds

  private val Known = Set("timeout", "logDerivation")

  /** `key -> value` for every `<namespace>.key=value` among `settings`; the value is `""` when there is no `=`. */
  def inNamespace(settings: List[String], namespace: String): List[(String, String)] =
    settings.collect {
      case setting if setting.startsWith(s"$namespace.") =>
        setting.stripPrefix(s"$namespace.") match {
          case s"$key=$value" => key -> value
          case key            => key -> ""
        }
    }

  /** The `timeout` setting (the last one, if repeated), or an error message starting with the key. */
  def timeout(settings: List[(String, String)]): Either[String, FiniteDuration] =
    lastValue(settings, "timeout") match {
      case None        => Right(DefaultTimeout)
      case Some(value) =>
        parseTimeout(value).toRight(s"timeout: expected a positive number of seconds or a duration such as 30s, got '$value'")
    }

  /** The `logDerivation` setting (the last one, if repeated), or an error message starting with the key. */
  def logDerivation(settings: List[(String, String)]): Either[String, Boolean] =
    lastValue(settings, "logDerivation") match {
      case None        => Right(false)
      case Some(value) => value.toBooleanOption.toRight(s"logDerivation: expected true or false, got '$value'")
    }

  def unknown(settings: List[(String, String)]): List[String] = settings.map(_._1).filterNot(Known).distinct

  private def lastValue(settings: List[(String, String)], key: String): Option[String] =
    settings.collect { case (`key`, value) => value }.lastOption

  private def parseTimeout(value: String): Option[FiniteDuration] =
    Try(Duration(value.trim.toDouble, SECONDS))
      .orElse(Try(Duration(value)))
      .toOption
      .collect { case d: FiniteDuration if d > Duration.Zero => d }
}
