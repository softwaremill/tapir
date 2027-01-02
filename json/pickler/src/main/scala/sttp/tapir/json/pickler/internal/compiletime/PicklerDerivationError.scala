package sttp.tapir.json.pickler.internal.compiletime

import scala.util.control.NoStackTrace

/** A derivation failure; its message becomes the compile error. */
final private[pickler] class PicklerDerivationError(message: String) extends Exception(message) with NoStackTrace

private[pickler] object PicklerDerivationError {

  /** ` (at Outer.field)` for a type nested in the derived one, given the path from the derived type down to it; empty for the derived type
    * itself.
    */
  private def at(path: List[String]): String = if (path.sizeIs > 1) s" (at ${path.mkString(".")})" else ""

  def unsupportedType(typeName: String, path: List[String], reasons: List[String]): PicklerDerivationError = PicklerDerivationError(
    s"Cannot derive Pickler for $typeName${at(path)}: no implicit Schema was found and the type is not an Option, collection, Map, " +
      s"singleton, case class or sealed hierarchy.\n${reasons.mkString("\n")}"
  )

  def noJsoniterCodec(typeName: String, path: List[String]): PicklerDerivationError = PicklerDerivationError(
    s"Cannot derive Pickler for $typeName${at(path)}: jsoniter-scala has no codec for it. Use a Scala collection or Option instead, " +
      s"or provide a given Pickler[$typeName]."
  )

  def noChildrenInSealedTrait(typeName: String): PicklerDerivationError =
    PicklerDerivationError(s"Cannot derive Pickler for $typeName: it is a sealed hierarchy with no children")

  def nonStringMapKey(keyTypeName: String, path: List[String]): PicklerDerivationError = PicklerDerivationError(
    s"Cannot derive Pickler for a Map with non-String keys ($keyTypeName)${at(path)}; use Pickler.picklerForMap with an explicit key " +
      "encoder."
  )

  /** The codec half needs the configuration as a *value* (its name transformations are invoked at compile time and the results handed to
    * `JsonCodecMaker` as literals), so a configuration that is only known at runtime cannot be supported.
    */
  def configurationNotStatic(configExpr: String, reason: String): PicklerDerivationError = PicklerDerivationError(
    s"""The PicklerConfiguration must be known at compile time, but `$configExpr` could not be evaluated: $reason
       |Define it as an `inline given`, built from `PicklerConfiguration.default` and its `with*` methods.
       |Functions passed to it (e.g. to `withToEncodedName`) may use the name and library code, but not values or methods defined in the
       |same module.""".stripMargin
  )

  /** A function from the `PicklerConfiguration` (`toEncodedName`, `toDiscriminatorValue`) was evaluated at compile time but threw. The
    * usual cause is a body referring to code compiled in the same module, which cannot be loaded at compile time.
    */
  def configurationFunctionFailed(function: String, input: String, cause: Throwable): PicklerDerivationError = {
    val root = Iterator.iterate(cause)(_.getCause).takeWhile(_ != null).toList.last
    val detail = Option(root.getMessage).getOrElse(root.getClass.getSimpleName)
    PicklerDerivationError(
      s"""The PicklerConfiguration's `$function` could not be evaluated at compile time for `$input`: $detail
         |Names are computed during derivation, so the function has to be evaluable there: keep it to calls on the name and on library
         |code (e.g. `_.toUpperCase`, `n => n + "_"`); values and methods defined in the same module cannot be used.""".stripMargin
    )
  }

  def notASealedHierarchy(typeName: String, macroName: String): PicklerDerivationError =
    PicklerDerivationError(s"$macroName can only be used with a sealed hierarchy or enum; $typeName is not one")

  def notAnEnumeration(typeName: String, nonSingletons: List[String]): PicklerDerivationError = PicklerDerivationError(
    s"""Pickler.derivedEnumeration can only be used with a sealed hierarchy or enum whose cases are all objects (or
       |parameterless enum cases); $typeName has cases with fields: ${nonSingletons.mkString(", ")}.
       |Use Pickler.derived[$typeName] or Pickler.oneOfUsingField instead.""".stripMargin
  )

  def enumerationInOneOfUsingField(typeName: String): PicklerDerivationError = PicklerDerivationError(
    s"""Pickler.oneOfUsingField cannot be used with $typeName: all its cases are objects, so it is encoded as a bare
       |string with no field to hold the discriminator. Use Pickler.derivedEnumeration[$typeName].customStringBased(...)
       |to choose how each case is rendered.""".stripMargin
  )

  def oneOfMappingNotStatic(detail: String): PicklerDerivationError = PicklerDerivationError(
    s"""Pickler.oneOfUsingField needs its mapping keys and `asString` function to be known at compile time: $detail
       |Use literal keys (e.g. `200 -> picklerOk`) and a lambda over them (e.g. `code => s"code-$$code"`).""".stripMargin
  )

  def incompleteOneOfMapping(typeName: String, unmapped: List[String]): PicklerDerivationError = PicklerDerivationError(
    s"""Pickler.oneOfUsingField for $typeName does not map every case of the hierarchy; missing: ${unmapped.mkString(", ")}.
       |Add a `value -> Pickler.derived[Case]` entry for each of them.""".stripMargin
  )

  def ambiguousOneOfMapping(typeName: String, detail: String): PicklerDerivationError =
    PicklerDerivationError(s"Pickler.oneOfUsingField for $typeName is ambiguous: $detail")

  /** A `JsonValueCodec[X]` alone cannot be honoured for a structural `X`: the schema would still be derived from the class, documenting a
    * shape the codec no longer writes.
    */
  def codecWithoutPickler(typeName: String, codecExpr: String): PicklerDerivationError = PicklerDerivationError(
    s"""Found a JsonValueCodec[$typeName] in scope ($codecExpr), but no Pickler[$typeName].
       |A codec on its own would be used for the JSON while the Schema is still derived from the class, so the two
       |could disagree. Provide a `given Pickler[$typeName]` instead (it carries both), or remove the codec.""".stripMargin
  )

  /** The schema of a type derived from its structure cannot be replaced on its own: the codec would still write the structure. */
  def schemaWithoutPickler(typeName: String, schemaExpr: String): PicklerDerivationError = PicklerDerivationError(
    s"""Found a Schema[$typeName] in scope ($schemaExpr), but no Pickler[$typeName].
       |The Schema would not be used: $typeName is documented from its structure, as the codec writes it. To customise the
       |documentation, use annotations (e.g. @description), or provide a `given Pickler[$typeName]` built with
       |Pickler.fromSchemaAndCodec, which carries both halves. Otherwise remove the Schema.""".stripMargin
  )

  /** jsoniter writes a tuple as a JSON array while tapir has no array-of-heterogeneous-elements schema (a case-class reading would document
    * an object with `_1`, `_2`, ... fields), so no agreeing pair exists.
    */
  def tupleNotSupported(typeName: String, path: List[String]): PicklerDerivationError = PicklerDerivationError(
    s"""Cannot derive Pickler for $typeName${at(path)}: tuples have no JSON schema in tapir (the codec would write an array,
       |the schema would document an object). Use a case class instead.""".stripMargin
  )

  def duplicateLeafValue(typeName: String, value: String, leaves: List[String]): PicklerDerivationError = PicklerDerivationError(
    s"""Cannot derive Pickler for $typeName: several subtypes are written as '$value': ${leaves.mkString(", ")}.
       |Rename one with @encodedName, or configure distinct discriminator values (e.g. withFullDiscriminatorValues).""".stripMargin
  )

  def invalidAnnotation(detail: String): PicklerDerivationError = PicklerDerivationError(s"Cannot derive Pickler: $detail")
}
