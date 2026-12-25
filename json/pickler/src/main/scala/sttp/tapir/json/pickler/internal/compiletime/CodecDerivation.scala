package sttp.tapir.json.pickler.internal.compiletime

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}
import hearth.MacroCommons
import hearth.fp.effect.*
import hearth.fp.instances.*
import hearth.fp.syntax.*
import hearth.std.*
import sttp.tapir.json.pickler.PicklerConfiguration
import sttp.tapir.json.pickler.internal.runtime.{CodecCombinators, LeafCodecs}

/** Derivation of the `JsonValueCodec` half of a `Pickler`, by **configuring `JsonCodecMaker.make`** rather than by generating reader/writer
  * code ourselves.
  *
  * ==Shape of the generated code==
  * {{{
  * {
  *   implicit lazy val codec$Address: JsonValueCodec[Address] = JsonCodecMaker.make[Address](<config for Address>)
  *   implicit lazy val codec$Status:  JsonValueCodec[Status]  = JsonCodecMaker.make[Status](<config for Status>)
  *   JsonCodecMaker.make[Person](<config for Person>)
  * }
  * }}}
  * One `make` per case class and per sealed hierarchy in the type graph, each with its own configuration. jsoniter finds the sibling codecs
  * through implicit search when it meets a nested type, which is what allows every configuration to be *local*: `fieldNameMapper` is keyed
  * by bare field name, so a graph-wide mapper could not express `@encodedName` on one class's `name` but not another's.
  *
  * ==Why the configuration is computed here==
  * jsoniter interprets its `CodecMakerConfig` argument at *its* expansion time, and only accepts trees made of literals and stable
  * references. tapir's `PicklerConfiguration` is a runtime value, so it is folded with `semiEval` first, its `toEncodedName` /
  * `toDiscriminatorValue` are *invoked* during our expansion ([[NameSupport]]), and the results are emitted as literal `Match` cases (see
  * [[PlatformSupport]]). The schema half splices the very same literals, so the two agree by construction.
  *
  * ==Knobs, and why each is set==
  *   - `transientEmpty(false)`: empty collections are written as `[]`.
  *   - `transientDefault(false)`: fields equal to their Scala default are still written.
  *   - `transientNone`: from `PicklerConfiguration.transientNone`, except for a class with an `Option` field whose default is not `None`
  *     (see `productUnit`).
  *   - `useDefaultForNullOrEmpty(false)`: a Scala default fills only a *missing* field; `null` in an `Option` field is `None` and `[]` an
  *     empty collection, as they were written.
  *   - `requireDiscriminatorFirst(false)`: the discriminator may appear anywhere in the object.
  *   - `allowRecursiveTypes(true)`: recursion is handled by jsoniter's own `def`s; the schema uses `SRef`.
  *   - `alwaysEmitDiscriminator(true)` on case classes: a leaf written on its own carries its discriminator, so that a member of a sealed
  *     hierarchy is encoded the same way whether it is written through the parent or through its own pickler. It is also what makes
  *     per-leaf codecs composable into the hierarchy codec: jsoniter delegates to the leaf's implicit and the leaf writes the tag itself.
  *     The leaf's schema documents the tag to match (`SchemaDerivation.deriveCaseClassSchema`).
  *   - `discriminatorFieldName(None)` on a hierarchy whose leaves are all singletons: such hierarchies are encoded as bare strings.
  *
  * ==`Either`==
  * jsoniter has no encoding for it, so an `Either[L, R]` in the graph gets a hand-written `CodecCombinators.either` val over the codecs of
  * its two sides (untagged, as tapir core's `Codec.eitherRight`). A side that has a val of its own is referenced; any other (a primitive, a
  * collection) gets an inline `make` under the base config.
  *
  * ==What is deliberately not supported==
  * tapir's `@default` annotation does not drive decoding: jsoniter fills a missing field only from a Scala default parameter and has no
  * hook for anything else. Scala default parameters *are* honoured; the schema half documents them, and rejects a `@default` without one.
  */
private[pickler] trait CodecDerivation {
  this: MacroCommons & StdExtensions & TypeShape & AnnotationSupport & NameSupport & PlatformSupport & ImplicitPicklerSupport =>

  private[compiletime] object CTypes {
    def CodecOf[A: Type]: Type[JsonValueCodec[A]] = Type.of[JsonValueCodec[A]]
    lazy val MakerConfig: Type[CodecMakerConfig] = Type.of[CodecMakerConfig]
    lazy val StringT: Type[String] = Type.of[String]
    lazy val BooleanT: Type[Boolean] = Type.of[Boolean]
    lazy val ListAnyT: Type[List[Any]] = Type.of[List[Any]]
    lazy val OptionStringT: Type[Option[String]] = Type.of[Option[String]]
    lazy val StringPF: Type[PartialFunction[String, String]] = Type.of[PartialFunction[String, String]]
    lazy val StringFn: Type[String => String] = Type.of[String => String]
    lazy val JBigDecimalT: Type[java.math.BigDecimal] = Type.of[java.math.BigDecimal]
    lazy val JBigIntegerT: Type[java.math.BigInteger] = Type.of[java.math.BigInteger]
  }

  /** References to the sibling vals of the generated block, by the type they are a codec for. */
  private type CodecRefs = TypeMap[UntypedExpr]

  /** One `implicit lazy val` of type `JsonValueCodec[tpe]` the generated code will contain: a `JsonCodecMaker.make` call, a hand-written
    * leaf codec from [[LeafCodecs]], a user pickler's codec, or a [[CodecCombinators]] call over sibling vals (hence the right-hand side is
    * a function of the block's references).
    */
  private final case class CodecVal(tpe: ??, rhs: CodecRefs => UntypedExpr)
  private object CodecVal {
    def const(tpe: ??, rhs: UntypedExpr): CodecVal = CodecVal(tpe, _ => rhs)
  }

  // -----------------------------------------------------------------------------------------------------------------
  // Entry point
  // -----------------------------------------------------------------------------------------------------------------

  def deriveCodec[A: Type](env: DerivationEnv): MIO[Expr[JsonValueCodec[A]]] =
    Log.namedScope(s"deriveCodec[${Type[A].prettyPrint}]") {
      implicit val CodecA: Type[JsonValueCodec[A]] = CTypes.CodecOf[A]
      val rootShape = classify[A]
      val state: Walk = MLocal.unsafeSharedParallel((TypeMap.empty[Unit].updated[A](()), Vector.empty[CodecVal]))
      for {
        // The root is subject to the same rule as nested types: `make[A]` never looks its own type up, so a bare
        // `given JsonValueCodec[A]` would be silently ignored while the user expects it to be honoured.
        _ <- rejectBareCodec[A](rootShape)
        // The root gets an implicit too. `make[A]` itself never looks its own type up (jsoniter pre-seeds the root as
        // "no implicit"), but a *nested* `make[Leaf]` whose field refers back to `A` must find it: otherwise jsoniter
        // would inline `A` there, under the leaf's configuration -- whose leaf-name mapper knows only that one leaf.
        (rootUnits, _) <- codecValFor[A](rootShape, env, isRoot = true)
          .map {
            case Nil   => List(CodecVal.const(Type[A].as_??, makeExpr[A](baseConfig(env.config)).asUntyped))
            case units => units
          }
          .parTuple(walkChildren(childrenOf(rootShape), env, state))
        units <- state.get.map(_._2.toList)
        _ <- Log.info(s"Emitting ${units.size} nested codec(s): ${units.map(_.tpe.Underlying.plainPrint).mkString(", ")}")
      } yield {
        // The last unit is the root's own codec, whatever else its shape needed emitted before it.
        val all = units ++ rootUnits
        def refsByType(refs: List[UntypedExpr]): CodecRefs = all.zip(refs).foldLeft(TypeMap.empty[UntypedExpr]) { case (m, (unit, ref)) =>
          import unit.tpe.Underlying as U
          m.updated[U](ref)
        }
        // `implicit` because jsoniter finds codecs for nested types through an implicit search and nothing else; `lazy` so that mutually
        // recursive codecs can refer to each other regardless of declaration order. All are declared before any is built, so that a
        // hand-written combinator (`Either`) can name its sibling codecs directly.
        val defs = all.zipWithIndex.map { case (unit, i) =>
          import unit.tpe.Underlying as U
          new CodecDef[U](unit, s"codec$$${Type[U].shortName}$$$i")
        }
        val declared = defs.foldLeft(ValDefsCache.empty)((cache, codec) => codec.declare(cache))
        val refs = defs.map(_.ref(declared))
        val built = defs.foldLeft(declared)((cache, codec) => codec.build(cache, refsByType(refs)))
        built.toValDefs.use(_ => refs.last.asTyped[JsonValueCodec[A]])
      }
    }

  private final class CodecDef[U: Type](unit: CodecVal, name: String) {
    private implicit val CodecU: Type[JsonValueCodec[U]] = CTypes.CodecOf[U]
    private val builder = ValDefBuilder.ofLazy[JsonValueCodec[U]](name).asImplicit

    def declare(cache: ValDefsCache): ValDefsCache = builder.forwardDeclare(cache, name)
    def ref(cache: ValDefsCache): UntypedExpr = cache.get0Ary[JsonValueCodec[U]](name).get.asUntyped
    def build(cache: ValDefsCache, refs: CodecRefs): ValDefsCache =
      builder.buildCachedWith(cache, name)(_ => unit.rhs(refs).asTyped[JsonValueCodec[U]])
  }

  private def makeExpr[A: Type](config: Expr[CodecMakerConfig]): Expr[JsonValueCodec[A]] = {
    implicit val CodecA: Type[JsonValueCodec[A]] = CTypes.CodecOf[A]
    implicit val ConfigT: Type[CodecMakerConfig] = CTypes.MakerConfig
    Expr.quote(JsonCodecMaker.make[A](Expr.splice(config)))
  }

  // -----------------------------------------------------------------------------------------------------------------
  // Type graph walk
  // -----------------------------------------------------------------------------------------------------------------

  /** The state of the walk over every type reachable from the root (dependencies first): the types already visited, and the vals emitted so
    * far. Shared between parallel branches rather than forked, so that a branch sees what the earlier ones visited, as in a sequential
    * walk; the branches are parallel only so that their errors are aggregated.
    */
  private type Walk = MLocal[(TypeMap[Unit], Vector[CodecVal])]

  private def makeUnit[A: Type](config: Expr[CodecMakerConfig]): CodecVal = CodecVal.const(Type[A].as_??, makeExpr[A](config).asUntyped)

  /** The vals `A` contributes to the block given its shape (usually one, for `A` itself; empty for the shapes jsoniter derives on its own).
    * Shared by the root and the nested walk; for the root, the last val must be `A`'s own codec.
    *
    * Unsupported shapes contribute nothing: the schema half, which always runs alongside, reports them.
    */
  private def codecValFor[A: Type](shape: Shape[A], env: DerivationEnv, isRoot: Boolean): MIO[List[CodecVal]] =
    shape match {
      case Shape.JavaBigDecimal()       => MIO.pure(List(javaBigDecimalVal[A]))
      case Shape.JavaBigInteger()       => MIO.pure(List(javaBigIntegerVal[A]))
      case Shape.RfcDateTime()          => MIO.pure(List(rfcDateTimeVal[A]))
      // jsoniter's `make` cannot type-check the case of an enum with parameters (`RichColor.Cyan.type`) on its own. Only the root: as a
      // leaf of a hierarchy, its codec would be found by the hierarchy's `make`, which writes the discriminator itself.
      case Shape.Singleton() if isRoot => MIO.pure(List(singletonVal[A]))
      case Shape.Product(_, params)     => productConfig[A](params, env).map(cfg => List(productUnit[A](params, cfg, env.config)))
      case Shape.Enumeration(_, leaves) => hierarchyConfig[A](leaves, asEnumeration = true, env).map(cfg => List(makeUnit[A](cfg)))
      case Shape.Coproduct(_, leaves)   => hierarchyConfig[A](leaves, asEnumeration = false, env).map(cfg => List(makeUnit[A](cfg)))
      case Shape.EitherOf(l, r)         => MIO.pure(List(eitherUnit[A](l, r, env.config)))
      case Shape.NestedOption(i, e)     => MIO.pure(nestedOptionUnits[A](i, e, env.config, isRoot))
      case _                            => MIO.pure(Nil)
    }

  // Hand-written codecs from `LeafCodecs`, for leaf types tapir has a `Schema` for but `JsonCodecMaker` cannot derive, or derives differently.

  private def javaBigDecimalVal[A: Type]: CodecVal = {
    implicit val JBigDecimalT: Type[java.math.BigDecimal] = CTypes.JBigDecimalT
    implicit val CodecBD: Type[JsonValueCodec[java.math.BigDecimal]] = CTypes.CodecOf[java.math.BigDecimal]
    CodecVal.const(Type[A].as_??, Expr.quote(LeafCodecs.javaBigDecimal).asUntyped)
  }

  private def javaBigIntegerVal[A: Type]: CodecVal = {
    implicit val JBigIntegerT: Type[java.math.BigInteger] = CTypes.JBigIntegerT
    implicit val CodecBI: Type[JsonValueCodec[java.math.BigInteger]] = CTypes.CodecOf[java.math.BigInteger]
    CodecVal.const(Type[A].as_??, Expr.quote(LeafCodecs.javaBigInteger).asUntyped)
  }

  private def rfcDateTimeVal[A: Type]: CodecVal = {
    implicit val OffsetDateTimeT: Type[java.time.OffsetDateTime] = ShapeTypes.OffsetDateTimeT
    implicit val ZonedDateTimeT: Type[java.time.ZonedDateTime] = ShapeTypes.ZonedDateTimeT
    implicit val CodecODT: Type[JsonValueCodec[java.time.OffsetDateTime]] = CTypes.CodecOf[java.time.OffsetDateTime]
    implicit val CodecZDT: Type[JsonValueCodec[java.time.ZonedDateTime]] = CTypes.CodecOf[java.time.ZonedDateTime]
    val codec =
      if (Type[A] =:= OffsetDateTimeT) Expr.quote(LeafCodecs.offsetDateTime).asUntyped
      else Expr.quote(LeafCodecs.zonedDateTime).asUntyped
    CodecVal.const(Type[A].as_??, codec)
  }

  private def singletonVal[A: Type]: CodecVal = {
    implicit val CodecA: Type[JsonValueCodec[A]] = CTypes.CodecOf[A]
    val value = SingletonValue.parse[A].toEither.toOption.get.singletonExpr
    CodecVal.const(Type[A].as_??, Expr.quote(CodecCombinators.singleton[A](Expr.splice(value))).asUntyped)
  }

  /** The codec of a sibling type: its val in the block when it has one, otherwise an inline `make` under the base config (primitives,
    * collections -- anything jsoniter derives on its own and we emit no val for).
    */
  private def refOrMake[S: Type](refs: CodecRefs, config: PicklerConfiguration): Expr[JsonValueCodec[S]] = {
    implicit val CodecS: Type[JsonValueCodec[S]] = CTypes.CodecOf[S]
    refs.get[S].map(_.asTyped[JsonValueCodec[S]]).getOrElse(makeExpr[S](baseConfig(config)))
  }

  private def eitherUnit[A: Type](left: ??, right: ??, config: PicklerConfiguration): CodecVal = {
    import left.Underlying as L
    import right.Underlying as R
    implicit val CodecL: Type[JsonValueCodec[L]] = CTypes.CodecOf[L]
    implicit val CodecR: Type[JsonValueCodec[R]] = CTypes.CodecOf[R]
    // `A` *is* `Either[L, R]`; the cast only tells the quote so.
    implicit val EitherLR: Type[Either[L, R]] = Type[A].asInstanceOf[Type[Either[L, R]]]
    implicit val CodecEither: Type[JsonValueCodec[Either[L, R]]] = CTypes.CodecOf[Either[L, R]]
    CodecVal(
      Type[A].as_??,
      refs =>
        Expr
          .quote(CodecCombinators.either[L, R](Expr.splice(refOrMake[L](refs, config)), Expr.splice(refOrMake[R](refs, config))))
          .asUntyped
    )
  }

  /** `A = Option[Option[X]]` flattened: `Some(Some(x))` is `x`, `Some(None)` and `None` are `null` (or omitted as a field), and `null`
    * decodes as `None`. That is what the schema (`SOption(SOption(X))`, i.e. a nullable `X`) documents, and what the other tapir JSON
    * modules do.
    *
    * The val is for the *inner* `Option[X]`: jsoniter's field writer unwraps the outer `Option` itself (that is how `transientNone` works)
    * and only then looks for a codec, so a val for `A` would never be consulted from a field. At the root, `make[A]` is not an option
    * either (it would look the inner type up and find our val, but the outer `Some(None)` would then become `null` while `None` became...
    * also `null` -- fine -- yet the root type of the block must be `A`), so a second val wraps the inner one.
    */
  private def nestedOptionUnits[A: Type](inner: ??, element: ??, config: PicklerConfiguration, isRoot: Boolean): List[CodecVal] = {
    import inner.Underlying as I
    import element.Underlying as X
    implicit val CodecX: Type[JsonValueCodec[X]] = CTypes.CodecOf[X]
    implicit val OptionX: Type[Option[X]] = Type[I].asInstanceOf[Type[Option[X]]]
    implicit val CodecOptionX: Type[JsonValueCodec[Option[X]]] = CTypes.CodecOf[Option[X]]
    val innerVal =
      CodecVal(Type[I].as_??, refs => Expr.quote(CodecCombinators.option[X](Expr.splice(refOrMake[X](refs, config)))).asUntyped)
    if (!isRoot) List(innerVal)
    else {
      implicit val OptionI: Type[Option[I]] = Type[A].asInstanceOf[Type[Option[I]]]
      implicit val CodecI: Type[JsonValueCodec[I]] = CTypes.CodecOf[I]
      implicit val CodecOptionI: Type[JsonValueCodec[Option[I]]] = CTypes.CodecOf[Option[I]]
      val rootVal =
        CodecVal(Type[A].as_??, refs => Expr.quote(CodecCombinators.option[I](Expr.splice(refOrMake[I](refs, config)))).asUntyped)
      List(innerVal, rootVal)
    }
  }

  /** Visit `A` (nested somewhere under the root): recurse into its children, then emit its codec if it needs one.
    *
    * A user-supplied `Pickler[A]` short-circuits the visit: its `codec` becomes the implicit for `A`, and nothing beneath `A` is looked at
    * -- whatever that pickler does for its own fields is its business.
    */
  private def walk[A: Type](env: DerivationEnv, state: Walk): MIO[Unit] =
    state.get.flatMap { case (visited, acc) =>
      if (visited.contains[A]) MIO.void
      else
        state.set((visited.updated[A](()), acc)) >> userPickler[A](env).flatMap {
          case Some(pickler) =>
            implicit val CodecA: Type[JsonValueCodec[A]] = CTypes.CodecOf[A]
            emit(state, List(CodecVal.const(Type[A].as_??, Expr.quote(Expr.splice(pickler).codec).asUntyped)))
          case None =>
            val shape = classify[A]
            rejectBareCodec[A](shape) >> walkChildren(childrenOf(shape), env, state)
              .parTuple(codecValFor[A](shape, env, isRoot = false))
              .flatMap { case (_, units) => emit(state, units) }
        }
    }

  private def emit(state: Walk, units: List[CodecVal]): MIO[Unit] =
    state.get.flatMap { case (visited, acc) => state.set((visited, acc ++ units)) }

  /** A `given JsonValueCodec[A]` with no `given Pickler[A]`, for a structural `A`, is refused.
    *
    * It would not even be honoured: the `implicit lazy val codec$A` this derivation emits sits in a tighter scope than the user's given and
    * wins the implicit search inside jsoniter, so the user's codec would be silently ignored (measured). Had it won instead, the JSON would
    * follow the codec while the schema still documented the class. Either outcome is wrong; a `Pickler[A]` carries both halves and is
    * honoured by both chains. Leaf types are exempt (their schema comes from an implicit `Schema` anyway, which the user controls the same
    * way).
    */
  private def rejectBareCodec[A: Type](shape: Shape[A]): MIO[Unit] = shape match {
    case _: Shape.Product[?] | _: Shape.Enumeration[?] | _: Shape.Coproduct[?] =>
      implicit val CodecA: Type[JsonValueCodec[A]] = CTypes.CodecOf[A]
      Expr.summonImplicit[JsonValueCodec[A]].toOption match {
        case Some(codec) => fail(PicklerDerivationError.codecWithoutPickler(Type[A].plainPrint, codec.plainPrint))
        case None        => MIO.pure(())
      }
    case _ => MIO.pure(())
  }

  private def walkChildren(children: List[??], env: DerivationEnv, state: Walk): MIO[Unit] =
    children.parTraverse { child =>
      import child.Underlying as Child
      walk[Child](env, state)
    }.void

  // -----------------------------------------------------------------------------------------------------------------
  // Per-type configuration
  // -----------------------------------------------------------------------------------------------------------------

  /** A case class's `make`, under `transientNone` unless an `Option` field's default is not `None`.
    *
    * jsoniter fills a missing field with its Scala default, so with `transientNone` a `None` in a field defaulting to `Some(3)` would be
    * read back as `Some(3)`. Such a class writes its `None`s as `null` instead, which jsoniter reads as `None` (a field's default only
    * replaces a *missing* `Option` field). jsoniter's `transientNone` is per `make`, hence per class, not per field.
    *
    * Whether the defaults are `None` is decided here when they can be evaluated at compile time (a class from a dependency), and at
    * runtime otherwise: the default of a class compiled together with the derivation can't be evaluated here, so both `make`s are emitted.
    */
  private def productUnit[A: Type](
      params: List[(String, Parameter)],
      configFor: Boolean => Expr[CodecMakerConfig],
      config: PicklerConfiguration
  ): CodecVal = {
    val optionDefaults =
      if (!config.transientNone) Nil
      else
        params.flatMap { case (_, param) =>
          import param.tpe.Underlying as Field
          classify[Field] match {
            case Shape.OptionOf(_) | Shape.NestedOption(_, _) => scalaDefaultExpr(param).toList
            case _                                            => Nil
          }
        }
    val evaluated = optionDefaults.map(_.semiEval.toOption)
    if (optionDefaults.isEmpty) makeUnit[A](configFor(config.transientNone))
    else if (evaluated.forall(_.isDefined)) makeUnit[A](configFor(evaluated.forall(_.contains(None))))
    else {
          implicit val CodecA: Type[JsonValueCodec[A]] = CTypes.CodecOf[A]
          implicit val AnyT: Type[Any] = ShapeTypes.AnyT
          implicit val ListAnyT: Type[List[Any]] = CTypes.ListAnyT
          val defaults = optionDefaults.foldRight(Expr.quote(List.empty[Any])) { (default, tail) =>
            Expr.quote(Expr.splice(default) :: Expr.splice(tail))
          }
          val omittingNone = makeExpr[A](configFor(true))
          val writingNull = makeExpr[A](configFor(false))
          CodecVal.const(
            Type[A].as_??,
            Expr
              .quote(if (CodecCombinators.allNone(Expr.splice(defaults))) Expr.splice(omittingNone) else Expr.splice(writingNull))
              .asUntyped
          )
    }
  }

  /** The knobs every `make` gets. Non-structural roots (primitives, collections, `Option`, `Map`) need nothing more; jsoniter derives them
    * directly.
    */
  private def baseConfig(config: PicklerConfiguration): Expr[CodecMakerConfig] = baseConfig(config, config.transientNone)

  private def baseConfig(config: PicklerConfiguration, transientNone: Boolean): Expr[CodecMakerConfig] = {
    implicit val ConfigT: Type[CodecMakerConfig] = CTypes.MakerConfig
    implicit val BooleanT: Type[Boolean] = CTypes.BooleanT
    val transientNoneExpr = Expr(transientNone)
    Expr.quote {
      CodecMakerConfig
        .withTransientEmpty(false)
        .withTransientDefault(false)
        .withTransientNone(Expr.splice(transientNoneExpr))
        .withUseDefaultForNullOrEmpty(false)
        .withRequireDiscriminatorFirst(false)
        .withAllowRecursiveTypes(true)
    }
  }

  /** The configuration of a case class's `make`, given its `transientNone` (see [[productUnit]]). */
  private def productConfig[A: Type](params: List[(String, Parameter)], env: DerivationEnv): MIO[Boolean => Expr[CodecMakerConfig]] = {
    val config = env.config
    implicit val ConfigT: Type[CodecMakerConfig] = CTypes.MakerConfig
    implicit val StringT: Type[String] = CTypes.StringT
    implicit val OptionStringT: Type[Option[String]] = CTypes.OptionStringT
    implicit val StringPF: Type[PartialFunction[String, String]] = CTypes.StringPF
    implicit val StringFn: Type[String => String] = CTypes.StringFn

    val renames: MIO[List[(String, String)]] =
      params
        .parTraverse { case (name, param) => encodedFieldName[A](param, name, config).fold(fail, MIO.pure).map(name -> _) }
        .map(_.filter { case (name, encoded) => encoded != name })

    renames.parTuple(discriminatorValue[A](env).fold(fail, MIO.pure)).flatMap { case (pairs, ownTag) =>
      // `alwaysEmitDiscriminator` needs a discriminator field name; jsoniter only acts on it when `A` has a sealed
      // parent, so setting both unconditionally is safe. The leaf mapper covers `A` itself, which is all a
      // stand-alone leaf codec can ever be asked about.
      val discriminator = Expr(Option(config.discriminator))
      val leafMapper = stringFunction(List(jsoniterLeafName[A] -> ownTag))
      def result(transientNone: Boolean): Expr[CodecMakerConfig] = {
        val withoutFields = Expr.quote {
          Expr
            .splice(baseConfig(config, transientNone))
            .withDiscriminatorFieldName(Expr.splice(discriminator))
            .withAdtLeafClassNameMapper(Expr.splice(leafMapper))
            .withAlwaysEmitDiscriminator(true)
        }
        if (pairs.isEmpty) withoutFields
        else {
          val fieldMapper = stringPartialFunction(pairs)
          Expr.quote(Expr.splice(withoutFields).withFieldNameMapper(Expr.splice(fieldMapper)))
        }
      }
      Log.info(s"${Type[A].prettyPrint}: field renames ${pairs.mkString("{", ", ", "}")}") >>
        MIO.pure((transientNone: Boolean) => result(transientNone))
    }
  }

  /** The configuration for a sealed hierarchy: bare strings for an enumeration (`Shape.Enumeration`), discriminated objects otherwise
    * (`Shape.Coproduct`).
    */
  private def hierarchyConfig[A: Type](
      leaves: List[(String, ??<:[A])],
      asEnumeration: Boolean,
      env: DerivationEnv
  ): MIO[Expr[CodecMakerConfig]] = {
    val config = env.config
    implicit val ConfigT: Type[CodecMakerConfig] = CTypes.MakerConfig
    implicit val StringT: Type[String] = CTypes.StringT // needed by `Expr(_: Option[String])`
    implicit val OptionStringT: Type[Option[String]] = CTypes.OptionStringT
    implicit val StringFn: Type[String => String] = CTypes.StringFn

    // Enumeration values are the cases' simple names, not discriminator values (`NameSupport.enumerationValue`);
    // `SchemaDerivation.deriveStringEnumSchema` documents the same literals.
    val values: MIO[List[String]] =
      (if (asEnumeration) MIO.pure(leaves.map { case (_, leaf) => import leaf.Underlying as Leaf; enumerationValue[Leaf] })
       else discriminatorValues(leaves, env)).flatMap(distinctLeafValues[A](leaves, _).fold(fail, MIO.pure))
    val jsoniterNames = leaves.map { case (_, leaf) => import leaf.Underlying as Leaf; jsoniterLeafName[Leaf] }

    if (leaves.isEmpty) fail(PicklerDerivationError.noChildrenInSealedTrait(Type[A].plainPrint))
    else
      values.flatMap { values =>
        val mapping = jsoniterNames.zip(values)
        val discriminator = Expr(if (asEnumeration) Option.empty[String] else Some(config.discriminator))
        val leafMapper = stringFunction(mapping)
        val result = Expr.quote {
          Expr
            .splice(baseConfig(config))
            .withDiscriminatorFieldName(Expr.splice(discriminator))
            .withAdtLeafClassNameMapper(Expr.splice(leafMapper))
        }
        Log.info(
          s"${Type[A].prettyPrint}: ${if (asEnumeration) "string enum" else s"discriminated by '${config.discriminator}'"}, " +
            s"leaves ${mapping.mkString("{", ", ", "}")}"
        ) >> MIO.pure(result)
      }
  }
}
