package sttp.tapir.json.pickler.internal.compiletime

import hearth.MacroCommons
import hearth.std.*
import sttp.tapir.Schema

/** Access to the annotations the tapir `Schema` derivation cares about.
  *
  * They are lowered to [[UntypedExpr]] so that the caller can re-type them as `Any` and splice them into a `List[Any]` that the runtime
  * helpers fold over — which keeps annotation *matching* out of the macro entirely.
  */
private[pickler] trait AnnotationSupport { this: MacroCommons & StdExtensions =>

  /** Annotations on a constructor parameter, including those inherited from a member of the same name declared on a base class or trait.
    *
    * Inheritance matters because tapir users routinely document a hierarchy once, on the parent:
    * {{{
    * sealed trait Pet { @description("name") def name: String }
    * case class Dog(name: String, @description("dog food") dogFood: String) extends Pet
    * }}}
    * `Dog.name` must pick up `@description("name")`: Hearth reports those as the parameter's `inheritedAnnotations`.
    *
    * An annotation declared on the parameter wins over an inherited one of the same type, which is what lets a subclass override a parent's
    * `@description`.
    */
  protected def allParamAnnotations[A: Type](param: Parameter, memberName: String): List[UntypedExpr] =
    allParamAnnotationsTyped[A](param, memberName).map(_.asUntyped)

  /** Same as [[allParamAnnotations]], but keeping the annotation types so that callers can look one up. */
  protected def allParamAnnotationsTyped[A: Type](param: Parameter, memberName: String): List[Expr_??] =
    withInheritanceAppliedTyped(declared(param.annotations), param.inheritedAnnotations.filterNot(isJavaAnnotation))

  /** The literal argument of a field's `@encodedName`, if the field has one.
    *
    * `Left` when the annotation is present but its argument is not a string literal: the codec half needs the value during expansion (it
    * becomes a jsoniter field-name mapping), so a computed argument cannot be honoured, and silently falling back to the configured
    * transformation would let the schema (which folds the annotation at runtime) disagree with the JSON.
    */
  protected def literalEncodedFieldName[A: Type](param: Parameter, memberName: String): Either[String, Option[String]] = {
    implicit val EncodedNameT: Type[Schema.annotations.encodedName] = Type.of[Schema.annotations.encodedName]
    allParamAnnotationsTyped[A](param, memberName)
      .find { annotation =>
        import annotation.Underlying as Ann
        Type[Ann] <:< Type[Schema.annotations.encodedName]
      } match {
      case None             => Right(None)
      case Some(annotation) =>
        literalStringArg(annotation.value) match {
          case Some(value) => Right(Some(value))
          case None        =>
            Left(
              s"@encodedName on field '$memberName' of ${Type[A].plainPrint} must be a string literal " +
                s"(got: ${annotation.value.plainPrint})"
            )
        }
    }
  }

  /** Whether a field has tapir's `@default`, declared or inherited. */
  protected def hasDefaultAnnotation[A: Type](param: Parameter, memberName: String): Boolean = {
    val DefaultCtor = Type.Ctor1.of[Schema.annotations.default]
    allParamAnnotationsTyped[A](param, memberName).exists(annotation => DefaultCtor.unapply(annotation.Underlying).isDefined)
  }

  /** Annotations on a type, including those inherited from its base classes.
    *
    * Note that `@encodedName` is deliberately *not* consumed from this list when building an `SName` — see `SchemaDerivation.sNameExpr`. A
    * parent's `@encodedName` must not rename its subtypes.
    */
  protected def allTypeAnnotations[A: Type]: List[UntypedExpr] =
    withInheritanceApplied(
      declared(Type[A].annotations),
      baseClassesOf[A].flatMap { base =>
        import base.Underlying as Base
        declared(Type[Base].annotations)
      }
    )

  private lazy val JavaAnnotationT: Type[java.lang.annotation.Annotation] = Type.of[java.lang.annotation.Annotation]

  // Java annotations (e.g. `@FunctionalInterface` on an interface of a Java enum) are interfaces, so the generated code could not
  // instantiate them.
  private def declared(annotations: List[Expr_??]): List[Expr_??] = annotations.filterNot(isJavaAnnotation)

  private def isJavaAnnotation(annotation: Expr_??): Boolean = {
    import annotation.Underlying as Ann
    Type[Ann] <:< JavaAnnotationT
  }

  /** Base classes of `A`, excluding `A` itself and the universal/`scala.*` ancestors that carry nothing useful. */
  private def baseClassesOf[A: Type]: List[??] =
    Type[A].baseClasses.filterNot { base =>
      import base.Underlying as Base
      val name = Type[Base].plainPrint
      (Base =:= Type[A]) || name.startsWith("scala.") || name == "java.lang.Object" || name == "java.io.Serializable"
    }

  /** Concatenate own and inherited annotations, dropping inherited ones already present (by type) on the member. */
  private def withInheritanceApplied(own: List[Expr_??], inherited: List[Expr_??]): List[UntypedExpr] =
    withInheritanceAppliedTyped(own, inherited).map(_.asUntyped)

  private def withInheritanceAppliedTyped(own: List[Expr_??], inherited: List[Expr_??]): List[Expr_??] =
    own ++ inherited.filterNot { i =>
      own.exists { o =>
        import o.Underlying as Own, i.Underlying as Inherited
        Type[Own] <:< Type[Inherited]
      }
    }

  /** The string argument of a single-string annotation, when it is a literal.
    *
    * Used for `@encodedName` on a type, which has to be known at compile time because it replaces the `SName` that other parts of the
    * derivation (notably the discriminator mapping) are built from.
    */
  protected def literalStringArg[Ann](annotation: Expr[Ann]): Option[String] =
    Annotations.decodedConstructorArguments(annotation).getOrElse(Nil) match {
      case List(Right(value: String)) => Some(value)
      case _                          => None
    }

  /** The first declared type-level `@encodedName` of `A`, when it is a string literal. Both derivation halves read it through this. */
  protected def typeEncodedName[A: Type]: Option[String] = firstTypeEncodedName[A].flatMap(literalStringArg(_))

  /** The first declared type-level `@encodedName` of `A`, printed, when its argument is not a string literal: such a name cannot be used,
    * as the names are computed during the expansion.
    */
  protected def nonLiteralTypeEncodedName[A: Type]: Option[String] =
    firstTypeEncodedName[A].filter(literalStringArg(_).isEmpty).map(_.plainPrint)

  private def firstTypeEncodedName[A: Type]: Option[Expr[Schema.annotations.encodedName]] = {
    implicit val EncodedNameT: Type[Schema.annotations.encodedName] = Type.of[Schema.annotations.encodedName]
    Type[A].annotationsOfType[Schema.annotations.encodedName].headOption
  }
}
