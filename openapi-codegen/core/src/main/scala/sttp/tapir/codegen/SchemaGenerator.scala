package sttp.tapir.codegen

import sttp.tapir.codegen.dedup.PackageReuseContext
import sttp.tapir.codegen.json.JsonSerdeLib
import sttp.tapir.codegen.json.JsonSerdeLib.JsonSerdeLib
import sttp.tapir.codegen.openapi.models.OpenapiModels.OpenapiDocument
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType._
import sttp.tapir.codegen.util.JavaEscape
import sttp.tapir.codegen.util.NameHelpers.{addName, formatClassName, formatValName, indent}

import scala.collection.mutable

object SchemaGenerator {
  def decl(isRecursive: Boolean): String = if (isRecursive) "def" else "lazy val"
  def schemaName(name: String) = {
    s"${formatValName(name)}TapirSchema"
  }
  def shimSchemaName(name: String) = {
    s"${formatValName(name)}TapirSchemaRef"
  }
  def blockingMutualRefs(mutualRefs: Seq[String])(s: String): String = if (mutualRefs.isEmpty) s
  else {
    val shadows = mutualRefs
      .map(r => s"  val ${schemaName(r)} = null // shadow mutually-recursive schema")
      .mkString("\n")
    s"""{
       |$shadows
       |  $s
       |}""".stripMargin
  }

  def generateSchemas(
      doc: OpenapiDocument,
      allSchemas: Map[String, OpenapiSchemaType],
      fullModelPath: String,
      jsonSerdeLib: JsonSerdeLib,
      maxSchemasPerFile: Int,
      schemasContainAny: Boolean,
      targetScala3: Boolean,
      packageReuse: PackageReuseContext
  ): Seq[(Option[String], String)] = {
    implicit val pkgReuse: PackageReuseContext = packageReuse
    val anySchemas: Seq[(String, ((Boolean, Seq[String])) => String)] =
      if (!schemasContainAny) Nil
      else if (jsonSerdeLib == JsonSerdeLib.Circe || jsonSerdeLib == JsonSerdeLib.Jsoniter)
        Seq(
          "anyTapirSchema" -> ((_: (Boolean, Seq[String])) =>
            "implicit lazy val anyTapirSchema: sttp.tapir.Schema[io.circe.Json] = sttp.tapir.Schema.any[io.circe.Json]"
          ),
          "anyObjTapirSchema" -> ((_: (Boolean, Seq[String])) =>
            "implicit lazy val anyObjTapirSchema: sttp.tapir.Schema[io.circe.JsonObject] = sttp.tapir.Schema.any[io.circe.JsonObject]"
          ),
          "anyArrTapirSchema" -> ((_: (Boolean, Seq[String])) =>
            "implicit lazy val anyArrTapirSchema: sttp.tapir.Schema[Vector[io.circe.Json]] = sttp.tapir.Schema.any[Vector[io.circe.Json]]"
          )
        )
      else throw new NotImplementedError("any not implemented for json libs other than circe and jsoniter")
    val extraSchemaRefs: Seq[Seq[(String, OpenapiSchemaType)]] = Seq(
      Seq("byteStringSchema" -> OpenapiSchemaByte(false)),
      anySchemas.map {
        case ("anyTapirSchema", _)    => "anyTapirSchema" -> OpenapiSchemaAny(false, AnyType.Any)
        case ("anyObjTapirSchema", _) => "anyObjTapirSchema" -> OpenapiSchemaAny(false, AnyType.Object)
        case ("anyArrTapirSchema", _) => "anyArrTapirSchema" -> OpenapiSchemaAny(false, AnyType.Array)
      }
    )

    def reffableType(t: OpenapiSchemaType) = t match {
      case _: OpenapiSchemaAny         => false
      case st: OpenapiSchemaSimpleType => st.isInstanceOf[OpenapiSchemaRef]
      case m: OpenapiSchemaArray       => m.items.isInstanceOf[OpenapiSchemaObject]
      case m: OpenapiSchemaMap         => m.items.isInstanceOf[OpenapiSchemaObject]
      case _                           => true
    }
    // For schema dedup, we create a reference object shim. This is because the parent may have more than one schema object.
    // The shim lets us avoid explicitly tracking the parent schema object whilst still avoiding implicit conflicts
    def refsObj(ring: Seq[(String, Boolean, OpenapiSchemaType, Seq[String])]): Option[String] = {
      val reused = ring
        .filter { case (_, _, t, _) => reffableType(t) }
        .map(_._1)
        .filter(PackageReuseContext.isReusedSchema(_, packageReuse))
      if (reused.isEmpty) None
      else
        Some {
          val decls = reused.map(name => s"def ${shimSchemaName(name)} = ${schemaName(name)}").mkString("\n  ")
          def imports = if (packageReuse.dependencyMeta.schemaObjectCount == 1)
            s"import ${packageReuse.dependencyModelPath}Schemas._"
          else
            (1 to packageReuse.dependencyMeta.schemaObjectCount)
              .map(i => s"import ${packageReuse.dependencyModelPath}Schemas$i._")
              .mkString("\n  ")

          s"""private object Refs {
           |  $imports
           |  $decls
           |}
           |""".stripMargin
        }
    }
    def parentImpl(name: String, t: OpenapiSchemaType)(fn: ((Boolean, Seq[String])) => String): ((Boolean, Seq[String])) => String =
      if (PackageReuseContext.isReusedSchema(name, packageReuse) && reffableType(t)) {
        { (_: (Boolean, Seq[String])) =>
          s"implicit lazy val ${schemaName(name)}: sttp.tapir.Schema[${formatClassName(name)}] = Refs.${shimSchemaName(name)}"
        }
      } else fn

    val openApiSchemasWithTapirSchemas: Map[String, ((Boolean, Seq[String])) => String] =
      doc.components
        .map(_.schemas.toSeq.flatMap {
          case (name, e: OpenapiSchemaEnum) =>
            Some(name -> parentImpl(name, e)({ (_: (Boolean, Seq[String])) =>
              s"implicit lazy val ${schemaName(name)}: sttp.tapir.Schema[${formatClassName(name)}] = sttp.tapir.Schema.derivedEnumeration.defaultStringBased"
            }))
          case (name, obj: OpenapiSchemaObject)   => Some(name -> parentImpl(name, obj)(schemaForObject(name, _, obj)))
          case (name, schema: OpenapiSchemaMap)   => Some(name -> parentImpl(name, schema)(schemaForMapOrArray(name, _, schema.items)))
          case (name, schema: OpenapiSchemaArray) => Some(name -> parentImpl(name, schema)(schemaForMapOrArray(name, _, schema.items)))
          case (_, _: OpenapiSchemaAny)           => None
          case (name, schema: OpenapiSchemaOneOf) =>
            Some(name -> parentImpl(name, schema)(genADTSchema(name, schema, _, if (fullModelPath.isEmpty) None else Some(fullModelPath))))
          // no need to generate schemas for simple type aliases
          case (_, schema: OpenapiSchemaSimpleType) if !schema.isInstanceOf[OpenapiSchemaRef] => None
          case (n, x) => throw new NotImplementedError(s"Only objects, enums, maps, arrays and oneOf supported! (for $n found ${x})")
        })
        .toSeq
        .flatMap(anySchemas ++ _)
        .toMap + ("byteStringSchema" -> { (_: (Boolean, Seq[String])) =>
        "implicit lazy val byteStringSchema: sttp.tapir.Schema[ByteString] = sttp.tapir.Schema.schemaForByteArray.map(ba => Some(toByteString(ba)))(bs => bs)"
      })

    // The algorithm here is to avoid mutually references between objects. It goes like this:
    // 1) Find all 'rings' -- that is, sets of mutually-recursive object references that will need to be defined in the same object
    // (e.g. the schemas for `case class A(maybeB: Option[B])` and `case class B(maybeA: Option[A])` would need to be defined together)
    val groupedByRing = constructRings(allSchemas)
    // 2) Order the definitions, such that objects appear before any places they're referenced
    val orderedLayers = orderLayers(groupedByRing)
    // 3) Group the definitions into at most `maxSchemasPerFile`, whilst avoiding splitting groups across files
    // We also return an `isRecursive` boolean here, so that we can appropriately use 'def' instead of 'lazy val' for
    // defns that would otherwise break in scala 3. Since this will _not_ break in scala 2, we return true _only_ when
    // the target is scala 3
    val foldedLayers = foldLayers(maxSchemasPerFile, targetScala3)(extraSchemaRefs ++ orderedLayers)
    // Our output will now only need to import the 'earlier' files into the 'later' files, and _not_ vice versa
    foldedLayers.map(ring =>
      refsObj(ring) -> ring.flatMap(r => openApiSchemasWithTapirSchemas.get(r._1).map(_((r._2, r._4)))).mkString("\n")
    )
  }
  // Group files into chunks of size < maxLayerSize
  // The boolean in the return signature indicates whether the schema is part of a recursive definition or not.
  // This is required since for scala 3, these schemas must be declared with `def` rather than `lazy val`.
  // The Seq[String] indicates other mutually-recursive refs.
  // This is required since for scala 2.13, these schemas will otherwise stackoverflow at runtime.
  private def foldLayers(
      maxLayerSize: Int,
      isScala3: Boolean
  )(layers: Seq[Seq[(String, OpenapiSchemaType)]]): Seq[Seq[(String, Boolean, OpenapiSchemaType, Seq[String])]] = {
    def withRecursiveBoolean(s: Seq[(String, OpenapiSchemaType)]): Seq[(String, Boolean, OpenapiSchemaType, Seq[String])] = {
      if (!isScala3) s.map { case (n, t) => (n, false, t, s.map(_._1).filterNot(_ == n)) }
      else if (s.size != 1) s.map { case (n, t) => (n, true, t, Nil) }
      else if (isSimpleRecursive(s.head._1, s.head._2)) s.map { case (n, t) => (n, true, t, Nil) }
      else s.map { case (n, t) => (n, false, t, Nil) }
    }

    layers.foldLeft(Seq.empty[Seq[(String, Boolean, OpenapiSchemaType, Seq[String])]]) { (acc, next) =>
      val mappedNext = withRecursiveBoolean(next)
      if (acc.isEmpty) Seq(mappedNext)
      else if (acc.last.size + next.size >= maxLayerSize) acc :+ mappedNext
      else {
        acc.init :+ (acc.last ++ mappedNext)
      }
    }
  }
  // Need to order rings so that leaf schemas are defined before parents
  private def orderLayers(layers: Seq[Seq[(String, OpenapiSchemaType)]]): Seq[Seq[(String, OpenapiSchemaType)]] = {
    def getDirectChildren(schema: OpenapiSchemaType): Set[String] = schema match {
      case r: OpenapiSchemaRef                                                                => Set(r.stripped)
      case _: OpenapiSchemaSimpleType | _: OpenapiSchemaEnum | _: OpenapiSchemaConstantString => Set.empty[String]
      case OpenapiSchemaArray(items, _, _, _)                                                 => getDirectChildren(items)
      case OpenapiSchemaNot(items)                                                            => getDirectChildren(items)
      case OpenapiSchemaMap(items, _, _)                                                      => getDirectChildren(items)
      case OpenapiSchemaOneOf(items, _)                                                       => items.flatMap(getDirectChildren).toSet
      case OpenapiSchemaAnyOf(items)                                                          => items.flatMap(getDirectChildren).toSet
      case OpenapiSchemaAllOf(items)                                                          => items.flatMap(getDirectChildren).toSet
      case OpenapiSchemaObject(kvs, _, _, _) => kvs.values.flatMap(f => getDirectChildren(f.`type`)).toSet
    }
    val withDirectChildren = layers.map { layer =>
      layer.map { case (k, v) => (k, v, getDirectChildren(v)) }
    }
    val initialSet: mutable.Set[Seq[(String, OpenapiSchemaType, Set[String])]] = mutable.Set(withDirectChildren*)
    val acquired = mutable.Set.empty[String]
    val res = mutable.ArrayBuffer.empty[Seq[(String, OpenapiSchemaType, Set[String])]]
    while (initialSet.nonEmpty) {
      // Find all schema 'rings' that depend only on 'already aquired' schemas and/or other members of the same ring
      val nextLayers = initialSet.filter(g => g.forall(_._3.forall(c => acquired.contains(c) || g.map(_._1).contains(c))))
      // remove these from the initial set, add to the 'acquired' set & res seq
      initialSet --= nextLayers
      // sorting here for output stability
      res ++= nextLayers.toSeq.sortBy(_.head._1)
      acquired ++= nextLayers.flatMap(_.map(_._1)).toSet
      if (initialSet.nonEmpty && nextLayers.isEmpty)
        throw new IllegalStateException(
          s"Cannot order layers until mutually-recursive references have been resolved. Unable to find all dependencies for ${initialSet.flatMap(_.map(_._1))}"
        )
    }

    res.map(_.map { case (k, v, _) => k -> v }).toSeq
  }
  // finds all mutually-recursive references, grouping mutually-recursive schemas into a single 'layer' seq
  private def constructRings(allSchemas: Map[String, OpenapiSchemaType]): Seq[Seq[(String, OpenapiSchemaType)]] = {
    val initialSet: mutable.Set[(String, OpenapiSchemaType)] = mutable.Set(allSchemas.toSeq*)
    val res = mutable.ArrayBuffer.empty[Seq[(String, OpenapiSchemaType)]]
    while (initialSet.nonEmpty) {
      val nextRing = mutable.ArrayBuffer.empty[(String, OpenapiSchemaType)]
      def recurse(next: (String, OpenapiSchemaType)): Unit = {
        val (nextName, nextSchema) = next
        nextRing += next
        initialSet -= next
        // Find all simple reference loops for a single candidate
        val refs = getReferencesToXInY(allSchemas, nextName, nextSchema, Set.empty, Seq(nextName))
        val newRefs = refs.flatMap(r => initialSet.find(_._1 == r))
        // New candidates may themselves have mutually-recursive references to other candidates that _don't_ have
        // 'loop' references to initial candidate, so we need to recurse here - e.g for
        // `case class A(maybeB: Option[B])`, `case class B(maybeA: Option[A], maybeC: Option[C])`, `case class C(maybeB: Option[B])`
        // we have the loops A -> B -> A, and B -> C -> B, but the loop A -> B -> C -> B -> A would not be detected by `getReferencesToXInY`
        // Fusing all simple loops should be a valid way of constructing the equivalence set.
        newRefs foreach recurse
      }
      // Select next candidate. Order lexicographically for stable output
      val next = initialSet.minBy(_._1)
      recurse(next)
      res += nextRing.distinct.sortBy(_._1).toSeq
    }
    res.toSeq
  }

  private def isSimpleRecursive(schemaName: String, schema: OpenapiSchemaType): Boolean = schema match {
    case r: OpenapiSchemaRef => r.stripped == schemaName
    // these types cannot contain a reference
    case _: OpenapiSchemaSimpleType | _: OpenapiSchemaEnum | _: OpenapiSchemaConstantString => false
    // descend into the sole child type
    case OpenapiSchemaArray(items, _, _, _) => isSimpleRecursive(schemaName, items)
    case OpenapiSchemaNot(items)            => isSimpleRecursive(schemaName, items)
    case OpenapiSchemaMap(items, _, _)      => isSimpleRecursive(schemaName, items)
    // descend into all child types
    case OpenapiSchemaOneOf(items, _)      => items.exists(isSimpleRecursive(schemaName, _))
    case OpenapiSchemaAllOf(items)         => items.exists(isSimpleRecursive(schemaName, _))
    case OpenapiSchemaAnyOf(items)         => items.exists(isSimpleRecursive(schemaName, _))
    case OpenapiSchemaObject(kvs, _, _, _) => kvs.values.exists(v => isSimpleRecursive(schemaName, v.`type`))
  }
  // find all simple reference loops starting at a single schema (e.g. A -> B -> C -> A)
  private def getReferencesToXInY(
      allSchemas: Map[String, OpenapiSchemaType],
      referent: String, // The stripped ref of the schema we're looking for references to
      referenceCandidate: OpenapiSchemaType, // candidate for mutually-recursive reference
      checked: Set[String], // refs we've already checked
      maybeRefs: Seq[String] // chain of refs from referent -> [...maybeRefs] -> referenceCandidate
  ): Set[String] = referenceCandidate match {
    case ref: OpenapiSchemaRef =>
      val stripped = ref.stripped
      // in this case, we have a chain of references from referent -> [...maybeRefs] -> referent, creating a mutually-recursive loop
      if (stripped == referent) maybeRefs.toSet
      // if already checked, skip
      else if (checked contains stripped) Set.empty
      // else add the ref to 'maybeRefs' chain and descend
      else {
        allSchemas
          .get(ref.stripped)
          .map(getReferencesToXInY(allSchemas, referent, _, checked + stripped, maybeRefs :+ stripped))
          .toSet
          .flatten
      }
    // these types cannot contain a reference
    case _: OpenapiSchemaSimpleType | _: OpenapiSchemaEnum | _: OpenapiSchemaConstantString => Set.empty
    // descend into the sole child type
    case OpenapiSchemaArray(items, _, _, _) => getReferencesToXInY(allSchemas, referent, items, checked, maybeRefs)
    case OpenapiSchemaNot(items)            => getReferencesToXInY(allSchemas, referent, items, checked, maybeRefs)
    case OpenapiSchemaMap(items, _, _)      => getReferencesToXInY(allSchemas, referent, items, checked, maybeRefs)
    // descend into all child types
    case OpenapiSchemaOneOf(items, _)      => items.flatMap(getReferencesToXInY(allSchemas, referent, _, checked, maybeRefs)).toSet
    case OpenapiSchemaAllOf(items)         => items.flatMap(getReferencesToXInY(allSchemas, referent, _, checked, maybeRefs)).toSet
    case OpenapiSchemaAnyOf(items)         => items.flatMap(getReferencesToXInY(allSchemas, referent, _, checked, maybeRefs)).toSet
    case OpenapiSchemaObject(kvs, _, _, _) =>
      kvs.values.flatMap(v => getReferencesToXInY(allSchemas, referent, v.`type`, checked, maybeRefs)).toSet
  }

  private def schemaForObject(name: String, recursionParams: (Boolean, Seq[String]), schema: OpenapiSchemaObject): String = {
    val baseName = addName("", name)
    val subs = schema.properties.collect {
      case (k, OpenapiAnnotatedSchema(`type`: OpenapiSchemaObject, _, _)) =>
        schemaForObject(addName(baseName, k), recursionParams, `type`)
      case (k, OpenapiAnnotatedSchema(OpenapiSchemaArray(`type`: OpenapiSchemaObject, _, _, _), _, _)) =>
        schemaForObject(addName(addName(baseName, k), "item"), recursionParams, `type`)
      case (k, OpenapiAnnotatedSchema(OpenapiSchemaMap(`type`: OpenapiSchemaObject, _, _), _, _)) =>
        schemaForObject(addName(addName(baseName, k), "item"), recursionParams, `type`)
      case (k, OpenapiAnnotatedSchema(_: OpenapiSchemaEnum, _, _))                              => schemaForEnum(addName(baseName, k))
      case (k, OpenapiAnnotatedSchema(OpenapiSchemaArray(_: OpenapiSchemaEnum, _, _, _), _, _)) =>
        schemaForEnum(addName(addName(baseName, k), "item"))
      case (k, OpenapiAnnotatedSchema(OpenapiSchemaMap(_: OpenapiSchemaEnum, _, _), _, _)) =>
        schemaForEnum(addName(addName(baseName, k), "item"))
    } match {
      case s if s.isEmpty => ""
      case s              => s.mkString("", "\n", "\n")
    }
    val (isRecursive, mutualRefs) = recursionParams
    s"${subs}implicit ${decl(isRecursive)} ${schemaName(baseName)}: sttp.tapir.Schema[${formatClassName(baseName)}] = ${blockingMutualRefs(mutualRefs)("sttp.tapir.Schema.derived")}"
  }
  private def schemaForMapOrArray(name: String, recursionParams: (Boolean, Seq[String]), schema: OpenapiSchemaType): String = {
    val subs = schema match {
      case `type`: OpenapiSchemaObject => Some(schemaForObject(s"${name}ObjectsItem", recursionParams, `type`))
      case _                           => None
    }
    subs.fold("")("\n" + _)
  }
  private def schemaForEnum(name: String): String =
    s"""implicit lazy val ${schemaName(name)}: sttp.tapir.Schema[${formatClassName(
        name
      )}] = sttp.tapir.Schema.derivedEnumeration.defaultStringBased"""

  private def genADTSchema(
      name: String,
      schema: OpenapiSchemaOneOf,
      recursionParams: (Boolean, Seq[String]),
      fullModelPath: Option[String]
  ): String = {
    val schemaIsWrapped = schema.types.exists(!_.isInstanceOf[OpenapiSchemaRef])
    val schemaImpl = schema match {
      case OpenapiSchemaOneOf(types, None) if schemaIsWrapped =>
        generateWrappedOneOfSchema(name, schema, fullModelPath)
      case OpenapiSchemaOneOf(_, None)                                            => "sttp.tapir.Schema.derived"
      case OpenapiSchemaOneOf(_, Some(Discriminator(propertyName, maybeMapping))) =>
        val mapping =
          maybeMapping.map(_.map { case (propName, fullRef) => propName -> fullRef.stripPrefix("#/components/schemas/") }).getOrElse {
            schema.types.map {
              case ref: OpenapiSchemaRef => ref.stripped -> ref.stripped
              case other                 =>
                throw new IllegalArgumentException(s"oneOf subtypes must be refs to explicit schema models, found $other for $name")
            }.toMap
          }
        val fullModelPrefix = fullModelPath.map(_ + ".") getOrElse ""
        val fields = mapping
          .map { case (propValue, fullRef) =>
            val fullClassName = fullModelPrefix + fullRef
            s""""${JavaEscape.escapeString(propValue)}" -> sttp.tapir.SchemaType.SRef(sttp.tapir.Schema.SName("${JavaEscape
                .escapeString(fullClassName)}"))"""
          }
          .mkString(",\n")
        s"""{
           |  val derived = implicitly[sttp.tapir.generic.Derived[sttp.tapir.Schema[${formatClassName(name)}]]].value
           |  derived.schemaType match {
           |    case s: sttp.tapir.SchemaType.SCoproduct[_] => derived.copy(schemaType = s.addDiscriminatorField(
           |      sttp.tapir.FieldName("${JavaEscape.escapeString(propertyName)}"),
           |      sttp.tapir.Schema.string,
           |      Map(
           |${indent(8)(fields)}
           |      )
           |    ))
           |    case _ => throw new IllegalStateException("Derived schema for $name should be a coproduct")
           |  }
           |}""".stripMargin
    }

    val (isRecursive, mutualRefs) = recursionParams
    s"implicit ${decl(isRecursive)} ${schemaName(name)}: sttp.tapir.Schema[${formatClassName(name)}] = ${blockingMutualRefs(mutualRefs)(schemaImpl)}"
  }

  private def generateWrappedOneOfSchema(name: String, schema: OpenapiSchemaOneOf, fullModelPath: Option[String]): String = {
    def tapirSchemaFor(t: OpenapiSchemaSimpleType): String = t match {
      case _: OpenapiSchemaBoolean                       => "sttp.tapir.Schema.schemaForBoolean"
      case n: OpenapiSchemaNumericType                   => s"sttp.tapir.Schema.schemaFor${n.scalaType}"
      case _: OpenapiSchemaString                        => "sttp.tapir.Schema.schemaForString"
      case _: OpenapiSchemaDate                          => "sttp.tapir.Schema.schemaForLocalDate"
      case _: OpenapiSchemaDateTime                      => "sttp.tapir.Schema.schemaForInstant"
      case _: OpenapiSchemaDuration                      => "sttp.tapir.Schema.schemaForJavaDuration"
      case _: OpenapiSchemaUUID                          => "sttp.tapir.Schema.schemaForUUID"
      case _: OpenapiSchemaByte | _: OpenapiSchemaBinary => "sttp.tapir.Schema.schemaForByteArray"
      case r: OpenapiSchemaRef                           => schemaName(r.stripped)
      case _: OpenapiSchemaAny                           => "anyTapirSchema"
      case other                                         =>
        throw new IllegalArgumentException(s"Unsupported wrapped oneOf type $other for $name")
    }
    val className = formatClassName(name)
    def wrapperCaseName(t: OpenapiSchemaSimpleType): String = t match {
      case _: OpenapiSchemaBoolean     => s"${className}Boolean"
      case n: OpenapiSchemaNumericType => s"$className${n.scalaType}"
      case s: OpenapiSchemaStringType  => s"$className${s.disambiguationSuffix}"
      case r: OpenapiSchemaRef         => s"$className${formatClassName(r.stripped)}"
      case _: OpenapiSchemaAny         => s"${className}Json"
      case other                       =>
        throw new IllegalArgumentException(s"Unsupported wrapped oneOf type $other for $name")
    }
    val variants = schema.types.map(t => wrapperCaseName(t) -> tapirSchemaFor(t))
    val subtypes = variants.map(_._2).mkString(",\n    ")
    val cases = variants
      .map { case (caseName, schemaExpr) =>
        s"case x: $caseName => Some(sttp.tapir.SchemaType.SchemaWithValue($schemaExpr, x.v))"
      }
      .mkString("\n      ")
    val fullName = fullModelPath.map(_ + "." + name).getOrElse(name)
    s"""{
       |  val subtypes = List[sttp.tapir.Schema[_]](
       |    $subtypes
       |  )
       |  sttp.tapir.Schema(
       |    schemaType = sttp.tapir.SchemaType.SCoproduct[${formatClassName(name)}](subtypes, None) {
       |      $cases
       |    },
       |    name = Some(sttp.tapir.Schema.SName("$fullName"))
       |  )
       |}""".stripMargin
  }
}
