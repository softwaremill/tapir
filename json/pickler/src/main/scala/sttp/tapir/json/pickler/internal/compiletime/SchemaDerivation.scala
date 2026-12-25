package sttp.tapir.json.pickler.internal.compiletime

import hearth.MacroCommons
import hearth.fp.effect.*
import hearth.fp.instances.*
import hearth.fp.syntax.*
import hearth.std.*
import sttp.tapir.Schema
import sttp.tapir.Schema.SName
import sttp.tapir.SchemaType.SProductField
import sttp.tapir.json.pickler.internal.runtime.SchemaUtils

/** Derivation of the tapir [[Schema]] half of a `Pickler`.
  *
  * The shapes produced here (names, field order, where the discriminator field goes, which annotations are folded) are pinned by
  * `SchemaDerivationTest`, and match what tapir core's `Schema.derived` produces for the same types.
  *
  * ==Design==
  * Every name (field names, type names, discriminator and enumeration values) is computed at expansion time by [[NameSupport]] from the
  * folded `PicklerConfiguration` and spliced as a literal — the same literal the codec half hands to `JsonCodecMaker`. The structure of the
  * schema is built by [[SchemaUtils]] at runtime, so that the macro reifies as little as possible.
  */
private[pickler] trait SchemaDerivation {
  this: MacroCommons & StdExtensions & TypeShape & AnnotationSupport & NameSupport & ImplicitPicklerSupport & PlatformSupport =>

  /** Centralised `Type.of` instances — see the note on `PicklerMacros.PTypes` for why these are not `implicit val`s at their use sites.
    */
  private[compiletime] object STypes {
    def SchemaOf[A: Type]: Type[Schema[A]] = Type.of[Schema[A]]
    def SchemaAny: Type[Schema[Any]] = Type.of[Schema[Any]]
    def ProductFieldOf[A: Type]: Type[SProductField[A]] = Type.of[SProductField[A]]
    lazy val SNameT: Type[SName] = Type.of[SName]
    lazy val StringT: Type[String] = Type.of[String]
    lazy val AnyT: Type[Any] = Type.of[Any]
    lazy val OptionAnyT: Type[Option[Any]] = Type.of[Option[Any]]
    lazy val ListAnyT: Type[List[Any]] = Type.of[List[Any]]
    lazy val ListStringT: Type[List[String]] = Type.of[List[String]]
    def ListOf[A: Type]: Type[List[A]] = Type.of[List[A]]
    lazy val SchemaAnyPair: Type[(Schema[Any], String)] = Type.of[(Schema[Any], String)]
    lazy val SchemaAnyPairs: Type[List[(Schema[Any], String)]] = Type.of[List[(Schema[Any], String)]]
    lazy val IntT: Type[Int] = Type.of[Int]
  }

  // -----------------------------------------------------------------------------------------------------------------
  // Context
  // -----------------------------------------------------------------------------------------------------------------

  /** Everything schema derivation needs, threaded through the recursion.
    *
    * `inProgress` is the recursion guard: a type is added before its children are derived and restored (not merely removed) afterwards, so
    * that sibling branches do not see each other's entries. `path` leads from the derived type to `tpe`, for error messages.
    */
  final case class SchemaCtx[A](
      tpe: Type[A],
      env: DerivationEnv,
      cache: MLocal[ValDefsCache],
      inProgress: MLocal[TypeMap[Unit]],
      path: List[String]
  ) {
    def cacheKey: String = SchemaDerivation.this.cacheKey(tpe)

    def nest[B: Type]: SchemaCtx[B] = SchemaCtx(Type[B], env, cache, inProgress, path)

    def nestAt[B: Type](segment: String): SchemaCtx[B] = SchemaCtx(Type[B], env, cache, inProgress, path :+ segment)
  }

  def sctx[A](implicit A: SchemaCtx[A]): SchemaCtx[A] = A

  implicit def currentSchemaType[A: SchemaCtx]: Type[A] = sctx.tpe

  // Only a hash bucket: the cache also compares the cached value's type with `=:=`.
  private def cacheKey[A](tpe: Type[A]): String = s"pickler-schema-for-${typeKey(using tpe)}"

  private def cacheName[A: Type]: String = s"schema_${Type[A].shortName}"

  /** Hoist a schema into a `lazy val` and return a reference to it.
    *
    * `lazy` (rather than `val`) is what lets mutually recursive schemas reference each other; hoisting at all is what stops a deep ADT from
    * inlining the same sub-schema at every occurrence.
    */
  private def setCachedAndGet[A: Type](
      cache: MLocal[ValDefsCache],
      instance: Expr[Schema[A]]
  ): MIO[Expr[Schema[A]]] = {
    val key = cacheKey(Type[A])
    implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
    cache.get0Ary[Schema[A]](key).flatMap {
      case Some(ref) => MIO.pure(ref)
      case None      =>
        cache.buildCachedWith(key, ValDefBuilder.ofLazy[Schema[A]](cacheName[A]))(_ => instance) >>
          cache.get0Ary[Schema[A]](key).map(_.getOrElse(instance))
    }
  }

  /** Run `body` with `A` marked as in-progress, restoring the previous set afterwards. */
  private def guardingRecursion[A: SchemaCtx, Out](body: => MIO[Out]): MIO[Out] =
    sctx.inProgress.get.flatMap { previous =>
      for {
        _ <- sctx.inProgress.set(previous.updated[A](()))
        result <- body
        _ <- sctx.inProgress.set(previous)
      } yield result
    }

  // -----------------------------------------------------------------------------------------------------------------
  // Pipeline
  // -----------------------------------------------------------------------------------------------------------------

  /** Tried in order: the cached schema, an `SRef` for a type currently being derived, the schema of a user-supplied `Pickler[A]`, and
    * finally structural derivation.
    *
    * A user-supplied `Pickler[A]` beats everything structural: it is the override mechanism, and the codec chain honours the same instance,
    * so schema and JSON stay in step. Safe to summon early only because `generic.auto` is ignored there (see `ImplicitPicklerSupport`).
    */
  def deriveSchemaFor[A: SchemaCtx]: MIO[Expr[Schema[A]]] =
    Log.namedScope(s"deriveSchema[${Type[A].prettyPrint}]") {
      implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
      sctx.cache.get0Ary[Schema[A]](sctx.cacheKey).flatMap {
        case Some(cached) => MIO.pure(cached)
        case None         =>
          sctx.inProgress.get.flatMap { inProgress =>
            if (inProgress.contains[A]) {
              implicit val SNameT: Type[SName] = STypes.SNameT
              val sName = sNameExpr[A]
              MIO.pure(Expr.quote(SchemaUtils.refSchema[A](Expr.splice(sName))))
            } else
              userPickler[A](sctx.env).flatMap {
                case Some(pickler) => setCachedAndGet[A](sctx.cache, Expr.quote(Expr.splice(pickler).schema))
                case None          => deriveStructuralSchema[A]
              }
          }
      }
    }

  /** Dispatch on the [[Shape]] shared with `CodecDerivation`, so that both halves take a type apart identically.
    *
    * Only the shapes that are not structural (`BuiltInScalar`, the Java numbers, `Opaque`) reach the implicit search for a `Schema[A]`.
    * That is where primitives, `String`, `java.time` types and any user-provided schema for a non-structural type are resolved —
    * `Schema.schemaForInt` and friends live on the `Schema` companion and need no import. Keeping the implicit search away from the
    * structural shapes is load-bearing: with `sttp.tapir.generic.auto.*` in scope, `Schema.derivedSchema` would resolve every case class
    * through magnolia instead of through this derivation (which names types and fold annotations differently), and summoning tapir's own
    * `Schema[Option[A]]` would make the *compiler* search for `Schema[A]`, out of our control. `summonExprIgnoring` would not help with the
    * latter: on Scala 3, an ignored implicit is still a candidate for the implicit parameters of the one found.
    *
    * The cost is that a user-supplied `given Schema[MyCaseClass]` cannot override structural derivation: overriding is done by supplying a
    * `Pickler`, not a `Schema`, so that the codec follows suit. Such a schema is reported instead ([[rejectBareSchema]]).
    */
  private def deriveStructuralSchema[A: SchemaCtx]: MIO[Expr[Schema[A]]] = {
    val shape = classify[A]
    val named = shape match {
      case Shape.Enumeration(_, leaves)                                        => Type[A].as_?? :: leafTypes(leaves)
      case _: Shape.Singleton[?] | _: Shape.Product[?] | _: Shape.Coproduct[?] => List(Type[A].as_??)
      case _                                                                   => Nil
    }
    Log.info(s"${Type[A].prettyPrint} classified as ${shape.getClass.getSimpleName}") >> rejectNonLiteralTypeEncodedNames(
      named
    ) >> (shape match {
      case Shape.BuiltInScalar() | Shape.JavaBigDecimal() | Shape.JavaBigInteger() | Shape.RfcDateTime() | Shape.Opaque() =>
        useImplicitSchema[A]
      // tapir core declares no `Schema[Char]`, but jsoniter writes a `Char` as a one-character string. Supplying the
      // matching `SString` here is what keeps the schema and the codec in agreement.
      case Shape.CharScalar()           => MIO.pure(Expr.quote(SchemaUtils.stringLikeSchema[A]))
      case Shape.ValueClass(inner)      => rejectBareSchema[A] >> deriveValueClassSchema[A](inner)
      case Shape.OptionOf(element)      => deriveOptionSchema[A](element)
      case Shape.NestedOption(inner, _) => deriveOptionSchema[A](inner)
      case Shape.EitherOf(left, right)  => deriveEitherSchema[A](left, right)
      case Shape.StringMap(value)       => deriveMapSchema[A](value)
      case Shape.NonStringMap(key, _)   => fail(PicklerDerivationError.nonStringMapKey(key.Underlying.plainPrint, sctx.path))
      case Shape.Collection(element)    => deriveCollectionSchema[A](element)
      case Shape.Tuple()                => fail(PicklerDerivationError.tupleNotSupported(Type[A].plainPrint, sctx.path))
      case Shape.NoJsoniterCodec()      => fail(PicklerDerivationError.noJsoniterCodec(Type[A].plainPrint, sctx.path))
      case Shape.Singleton()            => rejectBareSchema[A] >> guardingRecursion[A, Expr[Schema[A]]](deriveSingletonSchema[A])
      case Shape.Product(_, params)     =>
        rejectBareSchema[A] >> guardingRecursion[A, Expr[Schema[A]]](deriveCaseClassSchema[A](params))
      case Shape.Enumeration(_, leaves) =>
        rejectBareSchema[A] >> guardingRecursion[A, Expr[Schema[A]]](deriveStringEnumSchema[A](leaves))
      case Shape.Coproduct(_, leaves) =>
        rejectBareSchema[A] >> guardingRecursion[A, Expr[Schema[A]]](deriveCoproductSchema[A](leaves))
    })
  }

  /** The leaves of an enumeration have no schema of their own, so their names are checked with the enumeration's. */
  private def rejectNonLiteralTypeEncodedNames(types: List[??]): MIO[Unit] =
    types.parTraverse { tpe =>
      import tpe.Underlying as T
      nonLiteralTypeEncodedName[T] match {
        case Some(annotation) =>
          fail(
            PicklerDerivationError.invalidAnnotation(s"@encodedName on ${Type[T].plainPrint} must be a string literal (got: $annotation)")
          )
        case None => MIO.void
      }
    }.void

  private lazy val tapirSchemaDerivation: List[UntypedMethod] =
    UntypedType.fromTyped(using Type.of[Schema.type]).unsortedMethodsNamed("derivedSchema")

  /** A `given Schema[A]` with no `given Pickler[A]`, for a type whose schema is derived from its structure, is refused.
    *
    * It would be silently ignored, and honouring it would let the documentation drift from the JSON, which the codec half still writes from
    * the structure: a `Pickler[A]` carries both halves. `Schema.derivedSchema` (tapir's `generic.auto`) is not a user's schema.
    */
  private def rejectBareSchema[A: SchemaCtx]: MIO[Unit] = {
    implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
    Expr.summoning[Schema[A]].ignoring(tapirSchemaDerivation*).resolveAsOption match {
      case Some(schema) => fail(PicklerDerivationError.schemaWithoutPickler(Type[A].plainPrint, schema.plainPrint))
      case None         => MIO.void
    }
  }

  private def useImplicitSchema[A: SchemaCtx]: MIO[Expr[Schema[A]]] = {
    implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
    Expr.summonImplicit[Schema[A]].toOption match {
      case Some(expr) => MIO.pure(expr)
      case None       =>
        val ignoredPickler =
          if (hasSealedParent[A]) List("a Pickler for a subtype of a sealed hierarchy is not used; provide one for the parent instead")
          else Nil
        fail(
          PicklerDerivationError.unsupportedType(
            Type[A].plainPrint,
            sctx.path,
            s"no implicit Schema[${Type[A].plainPrint}] in scope" :: ignoredPickler
          )
        )
    }
  }

  /** An `AnyVal` wrapper is documented as its inner type, because that is how jsoniter writes it (unwrapped). Matches tapir core's own
    * `Schema.derived` for value classes.
    */
  private def deriveValueClassSchema[A: SchemaCtx](inner: ??): MIO[Expr[Schema[A]]] = {
    import inner.Underlying as Inner
    deriveSchemaFor[Inner](using sctx.nest[Inner]).map(schema => Expr.quote(Expr.splice(schema).asInstanceOf[Schema[A]]))
  }

  private def deriveOptionSchema[A: SchemaCtx](element: ??): MIO[Expr[Schema[A]]] = {
    import element.Underlying as Element
    deriveSchemaFor[Element](using sctx.nest[Element]).map { schema =>
      Expr.quote(SchemaUtils.optionSchema[Element](Expr.splice(schema)).asInstanceOf[Schema[A]])
    }
  }

  /** tapir core documents `Either` as an *untagged* coproduct of the two sides (`Schema.schemaForEither`), and the codec writes the bare
    * side value to match.
    */
  private def deriveEitherSchema[A: SchemaCtx](left: ??, right: ??): MIO[Expr[Schema[A]]] = {
    import left.Underlying as L
    import right.Underlying as R
    deriveSchemaFor[L](using sctx.nest[L]).parMap2(deriveSchemaFor[R](using sctx.nest[R])) { (l, r) =>
      Expr.quote(SchemaUtils.eitherSchema[L, R](Expr.splice(l), Expr.splice(r)).asInstanceOf[Schema[A]])
    }
  }

  private def deriveCollectionSchema[A: SchemaCtx](element: ??): MIO[Expr[Schema[A]]] = {
    import element.Underlying as Element
    deriveSchemaFor[Element](using sctx.nest[Element]).map { schema =>
      Expr.quote(SchemaUtils.collectionSchema[Element](Expr.splice(schema)).asInstanceOf[Schema[A]])
    }
  }

  private def deriveMapSchema[A: SchemaCtx](value: ??): MIO[Expr[Schema[A]]] = {
    import value.Underlying as Value
    // tapir's own convention (`SchemaMacros.generateSchemaForMap`): a `String` key contributes nothing to the name,
    // the value's name comes first and its type arguments are flattened in after it.
    val typeParams = typeNamesExpr(nameAndTypeArgumentNames[Value])
    deriveSchemaFor[Value](using sctx.nest[Value]).map { schema =>
      Expr.quote(SchemaUtils.mapSchema[Value](Expr.splice(schema), Expr.splice(typeParams)).asInstanceOf[Schema[A]])
    }
  }

  // -----------------------------------------------------------------------------------------------------------------
  // Shapes
  // -----------------------------------------------------------------------------------------------------------------

  /** A `case object` becomes a product with no fields — the discriminator field, if any, is added by the parent. */
  private def deriveSingletonSchema[A: SchemaCtx]: MIO[Expr[Schema[A]]] = {
    implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
    implicit val SNameT: Type[SName] = STypes.SNameT
    val name = sNameExpr[A]
    val annotations = typeAnnotationsExpr[A]
    setCachedAndGet[A](
      sctx.cache,
      Expr.quote {
        SchemaUtils.enrichSchema[A](
          SchemaUtils.productSchema[A](Expr.splice(name), SchemaUtils.emptyFieldList[A]),
          Expr.splice(annotations)
        )
      }
    )
  }

  /** A case class with a sealed parent also documents the discriminator field: its codec writes it (see `CodecDerivation`), also when used
    * on its own.
    */
  private def deriveCaseClassSchema[A: SchemaCtx](params: List[(String, Parameter)]): MIO[Expr[Schema[A]]] = {
    implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
    implicit val SNameT: Type[SName] = STypes.SNameT
    implicit val FieldT: Type[SProductField[A]] = STypes.ProductFieldOf[A]
    implicit val StringT: Type[String] = STypes.StringT

    val name = sNameExpr[A]
    val annotations = typeAnnotationsExpr[A]
    val discriminatorField = Expr(sctx.env.config.discriminator)
    val discriminator: Either[PicklerDerivationError, Option[Expr[String]]] =
      if (hasSealedParent[A]) discriminatorValue[A](sctx.env).map(v => Some(Expr(v))) else Right(None)

    discriminator
      .fold(fail, MIO.pure)
      .parTuple(params.parTraverse { case (fieldName, param) => deriveFieldExpr[A](fieldName, param) })
      .flatMap { case (discriminator, fields) =>
        val fieldsList = fields.foldRight(Expr.quote(SchemaUtils.emptyFieldList[A])) { (field, tail) =>
          Expr.quote(Expr.splice(field) :: Expr.splice(tail))
        }
        val product = Expr.quote {
          SchemaUtils.enrichSchema[A](
            SchemaUtils.productSchema[A](Expr.splice(name), Expr.splice(fieldsList)),
            Expr.splice(annotations)
          )
        }
        setCachedAndGet[A](
          sctx.cache,
          discriminator.fold(product) { value =>
            Expr.quote(SchemaUtils.withDiscriminatorField[A](Expr.splice(product), Expr.splice(discriminatorField), Expr.splice(value)))
          }
        )
      }
  }

  private def deriveFieldExpr[A: SchemaCtx](fieldName: String, param: Parameter): MIO[Expr[SProductField[A]]] = {
    import param.tpe.Underlying as Field
    implicit val AnyT: Type[Any] = STypes.AnyT
    implicit val FieldT: Type[SProductField[A]] = STypes.ProductFieldOf[A]
    implicit val OptionAnyT: Type[Option[Any]] = STypes.OptionAnyT

    val scalaName = Expr(fieldName)
    val index = Expr(param.index)
    val annotations = collectAnnotationsExpr(allParamAnnotations[A](param, fieldName))
    val scalaDefault = scalaDefaultExpr(param).fold(Expr.quote(Option.empty[Any]))(d => Expr.quote(Some(Expr.splice(d))))

    encodedFieldName[A](param, fieldName, sctx.env.config) match {
      case Left(error)                                                                => fail(error)
      case Right(_) if !param.hasDefault && hasDefaultAnnotation[A](param, fieldName) =>
        fail(
          PicklerDerivationError.invalidAnnotation(
            s"@default on field '$fieldName' of ${Type[A].plainPrint} requires a Scala default value"
          )
        )
      case Right(encoded) =>
        val encodedName = Expr(encoded)
        deriveSchemaFor[Field](using sctx.nestAt[Field](fieldName)).map { fieldSchema =>
          Expr.quote {
            SchemaUtils.productField[A](
              Expr.splice(scalaName),
              Expr.splice(encodedName),
              Expr.splice(fieldSchema).asInstanceOf[Schema[Any]],
              Expr.splice(index),
              Expr.splice(scalaDefault),
              Expr.splice(annotations)
            )
          }
        }
    }
  }

  /** A sealed hierarchy with at least one non-singleton leaf: a discriminated coproduct over the **leaves** (`Shape.Coproduct`), each leaf
    * paired with the discriminator value the codec writes for it.
    */
  private def deriveCoproductSchema[A: SchemaCtx](leaves: List[(String, ??<:[A])]): MIO[Expr[Schema[A]]] = {
    implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
    implicit val SchemaAnyT: Type[Schema[Any]] = STypes.SchemaAny
    implicit val SNameT: Type[SName] = STypes.SNameT
    implicit val StringT: Type[String] = STypes.StringT
    implicit val PairT: Type[(Schema[Any], String)] = STypes.SchemaAnyPair
    implicit val PairsT: Type[List[(Schema[Any], String)]] = STypes.SchemaAnyPairs

    val name = sNameExpr[A]
    val annotations = typeAnnotationsExpr[A]
    val discriminatorField = Expr(sctx.env.config.discriminator)

    leaves
      .parTraverse { case (_, leaf) =>
        import leaf.Underlying as Leaf
        discriminatorValue[Leaf](sctx.env)
          .fold(fail, MIO.pure)
          .parMap2(deriveSchemaFor[Leaf](using sctx.nestAt[Leaf](Type[Leaf].shortName))) { (value, leafSchema) =>
            val valueExpr = Expr(value)
            Expr.quote((Expr.splice(leafSchema).asInstanceOf[Schema[Any]], Expr.splice(valueExpr)))
          }
      }
      .flatMap { pairs =>
        val subtypesWithValues = pairs.foldRight(Expr.quote(Nil: List[(Schema[Any], String)])) { (pair, tail) =>
          Expr.quote(Expr.splice(pair) :: Expr.splice(tail))
        }
        subtypeIndexExpr[A](leaves).flatMap { subtypeIndex =>
          setCachedAndGet[A](
            sctx.cache,
            Expr.quote {
              SchemaUtils.enrichSchema[A](
                SchemaUtils.coproductSchema[A](
                  Expr.splice(name),
                  Expr.splice(subtypesWithValues),
                  Expr.splice(discriminatorField),
                  Expr.splice(subtypeIndex)
                ),
                Expr.splice(annotations)
              )
            }
          )
        }
      }
  }

  /** `(value: A) => value match { case _: Leaf0 => 0; case _: Leaf1 => 1; ... }`, the dispatch behind `SCoproduct.subtypeSchema` (and hence
    * `Schema.applyValidation`), built from the same leaf cases as [[TypeShape.leavesOf]].
    */
  private def subtypeIndexExpr[A: Type](leaves: List[(String, ??<:[A])]): MIO[Expr[A => Int]] = {
    implicit val IntT: Type[Int] = STypes.IntT

    def indexOf(leaf: ??<:[A]): Int = leaves.indexWhere { case (_, known) =>
      import known.Underlying as Known, leaf.Underlying as Leaf
      Type[Known] =:= Type[Leaf]
    }

    Enum.parse[A].toOption match {
      case None    => MIO.pure(Expr.quote((_: A) => -1))
      case Some(e) =>
        LambdaBuilder
          .of1[A]("value")
          .traverse { value =>
            e.matchOn[MIO, Int](value, leafCases(e)) {
              case Enum.Matched.Subtype(matched, _) => MIO.pure(Expr(indexOf(matched.tpe)))
              case Enum.Matched.Group(_, _)         => MIO.pure(Expr(-1))
            }.map(_.getOrElse(Expr(-1)))
          }
          .map(_.build[Int])
    }
  }

  /** An all-singleton hierarchy (`Shape.Enumeration`): `SString` plus a `Validator.enumeration` of the singleton values — the schema
    * counterpart of encoding it as a bare string.
    */
  private def deriveStringEnumSchema[A: SchemaCtx](children: List[(String, ??<:[A])]): MIO[Expr[Schema[A]]] = {
    implicit val SchemaA: Type[Schema[A]] = STypes.SchemaOf[A]
    implicit val SNameT: Type[SName] = STypes.SNameT
    implicit val ListA: Type[List[A]] = STypes.ListOf[A]
    implicit val ListStringT: Type[List[String]] = STypes.ListStringT
    implicit val StringT: Type[String] = STypes.StringT

    val name = sNameExpr[A]
    val annotations = typeAnnotationsExpr[A]

    val values = singletonValuesExpr[A](children)
    // The same literal the codec's leaf-name mapper produces (`NameSupport.enumerationValue`).
    val encodedNames = children.foldRight(Expr.quote(Nil: List[String])) { case ((_, child), tail) =>
      import child.Underlying as Child
      val childName = Expr(enumerationValue[Child])
      Expr.quote(Expr.splice(childName) :: Expr.splice(tail))
    }

    setCachedAndGet[A](
      sctx.cache,
      Expr.quote {
        SchemaUtils.enrichSchema[A](
          SchemaUtils.stringEnumSchema[A](Expr.splice(name), Expr.splice(values), Expr.splice(encodedNames)),
          Expr.splice(annotations)
        )
      }
    )
  }

  /** `List(Case1, Case2, ...)` for the singleton children of an enumeration; the caller guarantees they are singletons. */
  protected def singletonValuesExpr[A: Type](children: List[(String, ??<:[A])]): Expr[List[A]] = {
    implicit val ListA: Type[List[A]] = STypes.ListOf[A]
    children.foldRight(Expr.quote(Nil: List[A])) { case ((_, child), tail) =>
      import child.Underlying as Child
      val singleton = SingletonValue.parse[Child].toEither.toOption.get
      val value = singleton.singletonExpr.upcast[A]
      Expr.quote(Expr.splice(value) :: Expr.splice(tail))
    }
  }

  // -----------------------------------------------------------------------------------------------------------------
  // Names and annotations
  // -----------------------------------------------------------------------------------------------------------------

  /** `NameSupport.sNameOf[A]`, reified, except that type arguments which are type parameters are named at runtime (see [[typeNameExpr]]).
    * The codec half's discriminator values use `sNameOf[A]`; the default `toDiscriminatorValue` ignores the type arguments.
    */
  protected def sNameExpr[A: Type]: Expr[SName] =
    typeEncodedName[A] match {
      case Some(encoded) =>
        implicit val SNameT: Type[SName] = STypes.SNameT
        implicit val StringT: Type[String] = STypes.StringT
        val name = Expr(encoded)
        Expr.quote(SName(Expr.splice(name), Nil))
      case None => typeNameExpr[A]
    }

  /** `A`'s name and flattened type arguments, ignoring `@encodedName`. A type argument that is a type parameter, as in
    * `def boxed[T: Pickler] = Pickler.derived[Box[T]]`, is named by its pickler at runtime.
    */
  protected def typeNameExpr[A: Type]: Expr[SName] = {
    implicit val SNameT: Type[SName] = STypes.SNameT
    implicit val StringT: Type[String] = STypes.StringT
    val fullName = Expr(tapirFullName[A])
    val typeParameters = typeNamesExpr(flattenedTypeArgumentNames[A])
    Expr.quote(SName(Expr.splice(fullName), Expr.splice(typeParameters)))
  }

  private def typeNamesExpr(names: List[TypeArgumentName]): Expr[List[String]] = {
    implicit val StringT: Type[String] = STypes.StringT
    implicit val ListStringT: Type[List[String]] = STypes.ListStringT
    names.foldRight(Expr.quote(List.empty[String])) {
      case (TypeArgumentName.Static(name), tail) =>
        val nameExpr = Expr(name)
        Expr.quote(Expr.splice(nameExpr) :: Expr.splice(tail))
      case (TypeArgumentName.FromPickler(parameter, compileTimeNames), tail) =>
        import parameter.Underlying as P
        val fallback = Expr(compileTimeNames)
        summonUserPickler[P] match {
          case Some(pickler) => Expr.quote(SchemaUtils.typeArgumentNames(Expr.splice(pickler), Expr.splice(fallback)) ::: Expr.splice(tail))
          case None          => Expr.quote(Expr.splice(fallback) ::: Expr.splice(tail))
        }
    }
  }

  private def collectAnnotationsExpr(annotations: List[UntypedExpr]): Expr[List[Any]] = {
    implicit val AnyT: Type[Any] = STypes.AnyT
    implicit val ListAnyT: Type[List[Any]] = STypes.ListAnyT
    annotations.foldRight(Expr.quote(List.empty[Any])) { (annotation, tail) =>
      val typed: Expr[Any] = annotation.asTyped[Any]
      Expr.quote(Expr.splice(typed) :: Expr.splice(tail))
    }
  }

  protected def typeAnnotationsExpr[A: Type]: Expr[List[Any]] =
    collectAnnotationsExpr(allTypeAnnotations[A])
}
