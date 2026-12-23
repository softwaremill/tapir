package sttp.tapir.codegen

import sttp.tapir.codegen.endpoints.InAndOutComponents.{isEager, isStreaming}
import sttp.tapir.codegen.endpoints.Position
import sttp.tapir.codegen.endpoints.Position.Position
import sttp.tapir.codegen.openapi.models.GenerationDirectives.jsonBodyAsString
import sttp.tapir.codegen.openapi.models.OpenapiComponent
import sttp.tapir.codegen.openapi.models.OpenapiModels.{
  OpenapiDocument,
  OpenapiPath,
  OpenapiPathMethod,
  OpenapiRequestBody,
  OpenapiRequestBodyDefn,
  OpenapiRequestRef,
  OpenapiResponse,
  OpenapiResponseDef,
  OpenapiResponseRef
}
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType.{
  OpenapiAnnotatedSchema,
  OpenapiSchemaAllOf,
  OpenapiSchemaArray,
  OpenapiSchemaEnum,
  OpenapiSchemaMap,
  OpenapiSchemaObject,
  OpenapiSchemaOneOf,
  OpenapiSchemaRef
}
import sttp.tapir.codegen.util.{ContentTypes, NameHelpers, NameValidation}

import scala.annotation.tailrec
import scala.collection.mutable
import scala.util.Try

/** The location of a schema that is declared inline, from which the name of the type generated for it is derived.
  *
  * @param root
  *   The name of the type generated for whatever the inline schema is declared in: either a schema declared in `components/schemas`, or the
  *   body of a request or response.
  * @param segments
  *   The names of the properties leading to the inline schema, with an `item` segment for each array or map that is traversed.
  */
case class RefPath(root: String, segments: Seq[String] = Nil) {
  def /(segment: String): RefPath = copy(segments = segments :+ segment)

  /** The name of the type generated for the schema declared at this path. Each segment is appended in camel case. */
  def name: String = segments.foldLeft(root)(NameHelpers.addName)

  /** The reference by which the schema declared at this path is addressed, once it has been moved into `components/schemas`. */
  def ref: String = RefPath.schemaRefPrefix + name

  override def toString: String = (root +: segments).mkString("/")
}

object RefPath {
  private[codegen] val schemaRefPrefix = "#/components/schemas/"

  /** The path of a schema declared in `components/schemas` under the given name */
  def forSchema(name: String): RefPath = RefPath(NameHelpers.addName("", name))
}

/** Moves the schemas that a document declares inline into `components/schemas`, leaving a `$ref` where each was declared.
  *
  * An object, an enum or a oneOf may be declared inline: as a property of another schema, as the items of an array or the values of a map,
  * or as the body of a request or response. Each of these needs a named type to be generated for it. Rather than each of the generators
  * having to find the inline declarations and agree on what they are called, the declarations are named once, here, by their [[RefPath]],
  * and are from then on indistinguishable from schemas that the document declared explicitly.
  *
  * The names are derived as follows:
  *   - a property `bar` of the schema `Foo` is named `FooBar`
  *   - the items of an array, or the values of a map, are named for the array or map with the suffix `Item`
  *   - the body of a request is named for the endpoint with the suffix `Request`
  *   - the body of a response is named for the endpoint with the suffix `Response`, or `Err` for an error response. If the responses of an
  *     endpoint declare differing inline schemas, the status code is appended (and then the content type, if the bodies of a single status
  *     code differ).
  *
  * If the name derived for an inline schema is already taken by a different schema then generation fails, and one of the two needs to be
  * given an explicit name in the document.
  *
  * The schema of a body is only hoisted if the endpoint generator derives the type of the body from it. A body which is read as text or as
  * bytes is left as it was, since no type is generated for it whatever its schema declares.
  */
object InlineSchemaHoister {

  def hoist(doc: OpenapiDocument): OpenapiDocument = {
    // The names of the hoisted schemas are derived from names found in the document, so make sure that these are safe first
    NameValidation.validateDocumentNames(doc, useHeadTagForObjectNames = false)
    val declared = doc.components.map(_.annotatedSchemas).getOrElse(Map.empty[String, OpenapiAnnotatedSchema])
    val hoisting = new Hoisting(doc, declared)
    // sorted, so that which of two conflicting declarations is reported does not depend on the ordering of a map
    val walkedSchemas = declared.toSeq.sortBy(_._1).map { case (name, schema) =>
      name -> schema.copy(`type` = hoisting.walkDeclared(name, schema.`type`))
    }
    val walkedPaths = doc.paths.map(hoisting.walkPath)
    val allSchemas = walkedSchemas.toMap ++ hoisting.hoisted
    val components = doc.components match {
      case Some(c)                    => Some(c.copy(annotatedSchemas = allSchemas))
      case None if allSchemas.isEmpty => None
      case None                       => Some(OpenapiComponent(allSchemas))
    }
    doc.copy(paths = walkedPaths, components = components)
  }

  private def isOkStatus(code: String): Boolean = code.matches("[23]\\d\\d")

  private def isErrorStatus(code: String): Boolean = code == "default" || code.matches("[45]\\d\\d")

  @tailrec
  private def containsInlineDeclaration(schema: OpenapiSchemaType): Boolean = schema match {
    case _: OpenapiSchemaObject | _: OpenapiSchemaEnum | _: OpenapiSchemaOneOf => true
    case a: OpenapiSchemaArray                                                 => containsInlineDeclaration(a.items)
    case m: OpenapiSchemaMap                                                   => containsInlineDeclaration(m.items)
    case OpenapiSchemaAllOf(Seq(single))                                       => containsInlineDeclaration(single)
    case _                                                                     => false
  }

  /** Whether [[contentTypeMapper]] derives the type of a body from its schema. If it doesn't then the body is text or bytes, whatever its
    * schema declares, and no type needs to be generated for the schema. The cases here have to be kept in step with those of
    * [[contentTypeMapper]].
    *
    * Which xml library is in use isn't taken into account: the schema of an xml body is taken to be used even if there is none.
    */
  private def usesBodySchema(
      contentType: String,
      position: Position,
      defaultEager: Boolean,
      tapirCodegenDirectives: Set[String]
  ): Boolean =
    isStreaming(position, tapirCodegenDirectives) || (contentType match {
      case "text/plain" | "text/html"    => false
      case ct if ContentTypes.isXml(ct)  => true
      case ct if ContentTypes.isJson(ct) => !tapirCodegenDirectives.contains(jsonBodyAsString)
      case "multipart/form-data"         => true
      case _                             => !isEager(position, defaultEager, tapirCodegenDirectives)
    })

  // A body with an inline declaration, identified by the status code of its response (empty for a request) and its content type
  private case class InlineBody(code: String, contentType: String, schema: OpenapiSchemaType)

  private class Hoisting(doc: OpenapiDocument, declared: Map[String, OpenapiAnnotatedSchema]) {
    val hoisted: mutable.LinkedHashMap[String, OpenapiAnnotatedSchema] = mutable.LinkedHashMap.empty

    /** @param asDeclared
      *   the inline declaration, as it is in the document
      * @param walked
      *   the inline declaration, with whatever is declared inline inside it replaced by references
      */
    private def register(path: RefPath, asDeclared: OpenapiSchemaType, walked: OpenapiSchemaType): OpenapiSchemaRef = {
      val name = path.name
      // A schema declared under this name is compared as it is in the document, as it may not have been walked yet. If the two are the
      // same there, then they are the same once walked, as whatever is declared inside them is given the same names.
      val alreadyDeclared = declared.get(name).map(_.`type` == asDeclared).orElse(hoisted.get(name).map(_.`type` == walked))
      alreadyDeclared match {
        // the same schema is already declared under this name, so the declarations can share it
        case Some(true)  => ()
        case Some(false) =>
          throw new IllegalArgumentException(
            s"Cannot name the schema declared inline at $path: the name '$name' is already taken by a different schema. " +
              "Declare one of the two under components/schemas, with a name of its own."
          )
        case None => hoisted.update(name, OpenapiAnnotatedSchema(walked, None))
      }
      // The reference keeps the nullability of the declaration it stands in for
      OpenapiSchemaRef.nullableInline(path.ref, walked.nullable)
    }

    private def walkProperties(
        path: RefPath,
        properties: mutable.LinkedHashMap[String, OpenapiAnnotatedSchema]
    ): mutable.LinkedHashMap[String, OpenapiAnnotatedSchema] = {
      val walked = mutable.LinkedHashMap.empty[String, OpenapiAnnotatedSchema]
      properties.foreach { case (key, field) => walked.update(key, field.copy(`type` = walk(path / key, field.`type`))) }
      walked
    }

    /** Replaces the schema found at `path` with a reference, if it's an inline declaration. Otherwise descends into it. */
    def walk(path: RefPath, schema: OpenapiSchemaType): OpenapiSchemaType = schema match {
      case o: OpenapiSchemaObject          => register(path, o, o.copy(properties = walkProperties(path, o.properties)))
      case e: OpenapiSchemaEnum            => register(path, e, e)
      case o: OpenapiSchemaOneOf           => register(path, o, o)
      case a: OpenapiSchemaArray           => a.copy(items = walk(path / "item", a.items))
      case m: OpenapiSchemaMap             => m.copy(items = walk(path / "item", m.items))
      case OpenapiSchemaAllOf(Seq(single)) => OpenapiSchemaAllOf(Seq(walk(path, single)))
      case other                           => other
    }

    /** A schema declared in `components/schemas` already has a name, so only what's declared inside it is hoisted. */
    def walkDeclared(name: String, schema: OpenapiSchemaType): OpenapiSchemaType = {
      val path = RefPath.forSchema(name)
      schema match {
        case o: OpenapiSchemaObject => o.copy(properties = walkProperties(path, o.properties))
        case a: OpenapiSchemaArray  => a.copy(items = walk(path / "item", a.items))
        case m: OpenapiSchemaMap    => m.copy(items = walk(path / "item", m.items))
        case other                  => other
      }
    }

    def walkPath(path: OpenapiPath): OpenapiPath =
      path.copy(methods = path.methods.map(m => walkMethod(m.name(path.url).capitalize, m)))

    private def walkMethod(endpointName: String, method: OpenapiPathMethod): OpenapiPathMethod = {
      val directives = method.tapirCodegenDirectives
      val requestBody = method.requestBody.map(walkRequestBody(endpointName + "Request", directives, _))
      // successful responses and error responses are named separately, as they are grouped separately by the endpoint generator
      val resolvedResponses = method.responses.map(r => r -> resolveResponse(r))

      def namesFor(suffix: String, position: Position, include: String => Boolean): Map[(String, String), String] = {
        val bodies = resolvedResponses
          .flatMap(_._2)
          .filter(r => include(r.code))
          .flatMap(r => inlineBodies(r.code, position, directives, r.content.map(c => c.contentType -> c.schema)))
        names(endpointName + suffix, bodies)
      }

      val responseNames = namesFor("Response", Position.Response, isOkStatus) ++ namesFor("Err", Position.Err, isErrorStatus)
      val responses = resolvedResponses.map { case (original, maybeResolved) =>
        maybeResolved match {
          case Some(resolved) if resolved.content.exists(c => responseNames.contains((resolved.code, c.contentType))) =>
            val content = resolved.content.map { c =>
              responseNames.get((resolved.code, c.contentType)) match {
                case Some(name) => c.copy(schema = walk(RefPath(name), c.schema))
                case None       => c
              }
            }
            resolved.copy(content = content)
          case _ => original
        }
      }
      method.copy(requestBody = requestBody, responses = responses)
    }

    private def walkRequestBody(baseName: String, directives: Set[String], original: OpenapiRequestBody): OpenapiRequestBody = {
      val maybeResolved = resolveRequestBody(original)
      val namesByContentType = maybeResolved.toSeq
        .flatMap(r => names(baseName, inlineBodies("", Position.Request, directives, r.content.map(c => c.contentType -> c.schema))))
        .map { case ((_, contentType), name) => contentType -> name }
        .toMap
      maybeResolved match {
        case Some(resolved) if namesByContentType.nonEmpty =>
          val content = resolved.content.map { c =>
            namesByContentType.get(c.contentType) match {
              case Some(name) => c.copy(schema = walk(RefPath(name), c.schema))
              case None       => c
            }
          }
          resolved.copy(content = content)
        case _ => original
      }
    }

    // A reference which cannot be resolved is left for the generators to report
    private def resolveRequestBody(body: OpenapiRequestBody): Option[OpenapiRequestBodyDefn] = body match {
      case defn: OpenapiRequestBodyDefn => Some(defn)
      case ref: OpenapiRequestRef       => Try(ref.resolve(doc)).toOption
    }

    private def resolveResponse(response: OpenapiResponse): Option[OpenapiResponseDef] = response match {
      case defn: OpenapiResponseDef => Some(defn)
      case ref: OpenapiResponseRef  => Try(ref.resolve(doc)).toOption
    }

    /** The bodies of a request, or of a response, which declare a schema inline that the endpoint generator derives a type from. */
    private def inlineBodies(
        code: String,
        position: Position,
        directives: Set[String],
        schemasByContentType: Seq[(String, OpenapiSchemaType)]
    ): Seq[InlineBody] = {
      // As the endpoint generator has it: where there's a choice of content types, they're all read eagerly if any of them is
      val defaultEager = schemasByContentType.size > 1 && schemasByContentType.exists { case (ct, _) => ContentTypes.isEager(ct) }
      schemasByContentType.collect {
        case (contentType, schema)
            if containsInlineDeclaration(schema) && usesBodySchema(contentType, position, defaultEager, directives) =>
          InlineBody(code, contentType, schema)
      }
    }

    /** The names of the schemas for a group of bodies which would by default share `baseName`, by status code and content type. They do
      * share it if they declare the same schema. Otherwise the names are qualified by as much as is needed to tell them apart.
      */
    private def names(baseName: String, bodies: Seq[InlineBody]): Map[(String, String), String] = {
      val allTheSame = bodies.map(_.schema).distinct.size <= 1
      bodies.map { body =>
        val name =
          if (allTheSame) baseName
          else {
            val withCode = baseName + body.code.capitalize
            val sameForCode = bodies.filter(_.code == body.code).map(_.schema).distinct.size <= 1
            if (sameForCode) withCode else withCode + NameHelpers.strippedToCamelCase(body.contentType).capitalize
          }
        (body.code, body.contentType) -> name
      }.toMap
    }
  }
}
