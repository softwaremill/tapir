package sttp.tapir.json.pickler.internal.compiletime

import hearth.MacroCommons
import hearth.fp.effect.*
import sttp.tapir.json.pickler.Pickler
import sttp.tapir.json.pickler.generic.auto

/** Looking up a user-supplied `Pickler[X]` for a type nested in the one being derived.
  *
  * ==Why `generic.auto` is ignored==
  * With `generic.auto.*` in scope, `Pickler[X]` always has a candidate: `auto.picklerForType[X]`, which expands to `Pickler.derived[X]` —
  * our own macro. Summoning it from inside a derivation would start a *nested* derivation for every field type, recursing forever on cyclic
  * types and exponentially on deep ones. It is therefore excluded from the search, and the type is derived structurally; a user's `given`
  * is found normally.
  *
  * ==Exclusions==
  * `DerivationEnv.implicitLookupExclusions` lists the types never looked up: the root (a `given p: Pickler[A] = Pickler.derived[A]` would
  * otherwise find itself) and, for `oneOfUsingField`, the mapped leaves.
  *
  * A type with a sealed parent is never looked up either: a user pickler for it writes the discriminator value of its own configuration,
  * which the parent's codec may not read.
  *
  * A *derived* user pickler (see `PlatformSupport.isDerivedPickler`) is ignored when its type refers back to an excluded type, e.g. `B` in
  * `case class A(b: B) derives Pickler; case class B(a: List[A]) derives Pickler`: each pickler's schema would need the other's, so
  * initialising either would deadlock. Such a type is derived structurally. Any other user pickler is used.
  */
private[pickler] trait ImplicitPicklerSupport { this: MacroCommons & PlatformSupport & TypeShape & NameSupport =>

  private var memo = TypeMap.empty[Option[Expr_??]]

  private def PicklerOf[A: Type]: Type[Pickler[A]] = Type.of[Pickler[A]]

  private lazy val autoDerivation: List[UntypedMethod] = {
    implicit val AutoT: Type[auto.type] = Type.of[auto.type]
    Type[auto.type].unsortedMethodsNamed("picklerForType").map(_.asUntyped)
  }

  /** The user pickler to use for a nested `A`: none for excluded types, subtypes of a sealed hierarchy, or derived picklers referring back
    * to an excluded type.
    */
  protected def userPickler[A: Type](env: DerivationEnv): MIO[Option[Expr[Pickler[A]]]] =
    if (env.implicitLookupExclusions.contains[A] || hasSealedParent[A]) MIO.pure(None)
    else
      summonUserPickler[A] match {
        case Some(expr) if isDerivedPickler(expr.asUntyped) && refersTo[A](env.implicitLookupExclusions) =>
          Log
            .info(s"Ignoring user-supplied Pickler for ${Type[A].prettyPrint}, which refers back to the derived type: ${expr.prettyPrint}")
            .as(None)
        case Some(expr) => Log.info(s"Using user-supplied Pickler for ${Type[A].prettyPrint}: ${expr.prettyPrint}").as(Some(expr))
        case None       => MIO.pure(None)
      }

  /** A user-supplied `Pickler[A]`, ignoring `generic.auto`; also used for a type parameter, whose name only its pickler knows. */
  protected def summonUserPickler[A: Type]: Option[Expr[Pickler[A]]] =
    memo.get[A] match {
      case Some(cached) => cached.map(_.value.asInstanceOf[Expr[Pickler[A]]])
      case None         =>
        implicit val PicklerA: Type[Pickler[A]] = PicklerOf[A]
        val found = Type[Pickler[A]].summonExprIgnoring(autoDerivation*).toOption
        memo = memo.updated[A](found.map(_.as_??))
        found
    }

  /** Whether a type reachable from `A`'s fields, elements or subtypes is in `targets`. Types with a non-derived user pickler are not looked
    * into, as `A`'s derivation does not look into them either; this also stops at the user pickler a polymorphically recursive type needs.
    */
  private def refersTo[A: Type](targets: TypeMap[Unit]): Boolean = {
    var visited = TypeMap.empty[Unit]
    def handWritten[B: Type]: Boolean = !hasSealedParent[B] && summonUserPickler[B].exists(p => !isDerivedPickler(p.asUntyped))
    def loop[B: Type]: Boolean = !visited.contains[B] && {
      visited = visited.updated[B](())
      childrenOf(classify[B]).exists { child =>
        import child.Underlying as C
        targets.contains[C] || (!handWritten[C] && loop[C])
      }
    }
    loop[A]
  }
}
