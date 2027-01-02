package sttp.tapir.json.pickler.internal.compiletime

import hearth.MacroCommons

/** The few operations the codec derivation needs that Hearth does not abstract over, implemented per platform.
  *
  * Everything here exists because the codec half delegates to `jsoniter-scala-macros`' `JsonCodecMaker.make`, whose configuration is
  * interpreted at *its* expansion time by walking the argument tree (`CompileTimeEval` in `jsoniter-scala-macros`). That interpreter
  * accepts a narrow set of tree shapes, so the trees have to be built by hand rather than with `Expr.quote` (see the notes on
  * `PlatformSupportScala3` for the shapes that were found to work).
  *
  * They are declared here, against Hearth's abstract `MacroCommons` types, because the derivation traits are written against those; the
  * implementation in `PlatformSupportScala3` needs `quotes.reflect`, whose concrete types the derivation traits cannot use.
  */
private[pickler] trait PlatformSupport { this: MacroCommons =>

  /** `{ case "k1" => "v1"; case "k2" => "v2" }: PartialFunction[String, String]` — for `withFieldNameMapper`.
    *
    * The caller guarantees `pairs` is non-empty; an empty mapper should simply not be passed to jsoniter.
    */
  protected def stringPartialFunction(pairs: List[(String, String)]): Expr[PartialFunction[String, String]]

  /** `(x: String) => x match { case "k1" => "v1"; ...; case other => other }` — for `withAdtLeafClassNameMapper`. */
  protected def stringFunction(pairs: List[(String, String)]): Expr[String => String]

  /** The name jsoniter hands to `adtLeafClassNameMapper` for this leaf, e.g. `pkg.Outer.Inner` (no object `$`). */
  protected def jsoniterLeafName[A: Type]: String

  /** The type arguments of `A`, flattened and fully qualified the way tapir core's `SNameMacros.extractTypeArguments` does it:
    * `Foo[Bar[Baz], Qux]` gives `List("Bar", "Baz", "Qux")`. Empty for a non-applied type.
    */
  protected final def flattenedTypeArguments[A: Type]: List[String] = flattenedTypeArgumentNames[A].flatMap(_.compileTimeNames)

  /** As [[flattenedTypeArguments]], but a type argument that is a type parameter (of an enclosing method or class) is named at runtime. */
  protected def flattenedTypeArgumentNames[A: Type]: List[TypeArgumentName]

  /** The name(s) a type argument contributes to a flattened type name. */
  protected sealed trait TypeArgumentName {
    def compileTimeNames: List[String]
  }
  protected object TypeArgumentName {

    /** Known at compile time. */
    final case class Static(name: String) extends TypeArgumentName {
      def compileTimeNames: List[String] = List(name)
    }

    /** A type parameter, named by its pickler at runtime; `compileTimeNames` (the parameter's own) if it has no pickler with a name. */
    final case class FromPickler(tpe: ??, compileTimeNames: List[String]) extends TypeArgumentName
  }

  /** `A`'s own name followed by [[flattenedTypeArgumentNames]], as when `A` is itself a type argument. */
  protected def nameAndTypeArgumentNames[A: Type]: List[TypeArgumentName]

  /** The name of `A`'s schema in the `ValDefsCache`: its *dealiased* printed form, so that `type Id = UUID` and `UUID` share one entry. Not
    * unique (two local classes of the same name print the same), which is fine there: the cache also compares types.
    */
  protected def typeKey[A: Type]: String

  /** The fully-qualified name tapir core's `SNameMacros.typeFullName[A]` produces — the base of the `SName` that `NameSupport.sNameOf`
    * builds, hence the input to `toDiscriminatorValue`.
    */
  protected def tapirFullName[A: Type]: String

  /** The string an all-singleton hierarchy's case is written as: the case's simple name (`VariantB`, `Cyan`), or its type-level
    * `@encodedName`. Deliberately *not* run through `toDiscriminatorValue`: an enumeration value is not a discriminator, so e.g.
    * `withFullKebabCaseDiscriminatorValues` must not turn a plain enum value into `sttp.tapir...variant-b`. Users who want a different
    * rendering have `derivedEnumeration[T].customStringBased`.
    */
  protected def enumCaseName[A: Type](encodedName: Option[String]): String =
    encodedName.getOrElse(tapirFullName[A].split('.').last)

  /** Whether `expr`, a summoned pickler, comes from `derives Pickler` or is a `Pickler.derived` call, possibly expanded or behind a given
    * whose tree is available.
    */
  protected def isDerivedPickler(expr: UntypedExpr): Boolean
}
