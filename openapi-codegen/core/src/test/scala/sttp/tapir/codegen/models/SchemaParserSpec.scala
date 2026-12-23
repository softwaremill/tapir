package sttp.tapir.codegen.openapi.models

import sttp.tapir.codegen.openapi.models.OpenapiModels.OpenapiResponseContent
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType.{
  AnyType,
  NumericRestrictions,
  OpenapiSchemaAny,
  OpenapiSchemaArray,
  OpenapiSchemaDate,
  OpenapiSchemaDateTime,
  OpenapiSchemaDuration,
  OpenapiAnnotatedSchema,
  OpenapiSchemaInt,
  OpenapiSchemaMap,
  OpenapiSchemaObject,
  OpenapiSchemaString
}
import sttp.tapir.codegen.openapi.models.OpenapiSecuritySchemeType.{
  OpenapiSecuritySchemeApiKeyType,
  OpenapiSecuritySchemeBasicType,
  OpenapiSecuritySchemeBearerType
}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.Checkers

import scala.collection.mutable

class SchemaParserSpec extends AnyFlatSpec with Matchers with Checkers {
  import io.circe.yaml.parser
  import cats.implicits._
  import io.circe._

  it should "parse basic-structure (object) yaml" in {
    // https://swagger.io/docs/specification/basic-structure/
    val yaml = """
      |schemas:
      |  User:
      |    type: object
      |    properties:
      |      id:
      |        type: integer
      |      name:
      |        type: string
      |    # Both properties are required
      |    required:
      |      - id
      |      - name""".stripMargin

    val res = parser
      .parse(yaml)
      .leftMap(err => err: Error)
      .flatMap(_.as[Option[OpenapiComponent]])

    res shouldBe Right(
      Some(
        OpenapiComponent(
          Map(
            "User" -> OpenapiAnnotatedSchema(
              OpenapiSchemaObject(
                mutable.LinkedHashMap(
                  "id" -> OpenapiAnnotatedSchema(OpenapiSchemaInt(false, NumericRestrictions()), None),
                  "name" -> OpenapiAnnotatedSchema(OpenapiSchemaString(false), None)
                ),
                Seq("id", "name"),
                false
              ),
              None
            )
          )
        )
      )
    )
  }

  it should "parse map" in {
    val yaml = """
      |schemas:
      |  User:
      |    type: object
      |    properties:
      |      attributes:
      |        type: object
      |        additionalProperties:
      |          type: string
      |    required:
      |      - attributes""".stripMargin

    val res = parser
      .parse(yaml)
      .leftMap(err => err: Error)
      .flatMap(_.as[OpenapiComponent])

    res shouldBe Right(
      OpenapiComponent(
        Map(
          "User" -> OpenapiAnnotatedSchema(
            OpenapiSchemaObject(
              mutable.LinkedHashMap("attributes" -> OpenapiAnnotatedSchema(OpenapiSchemaMap(OpenapiSchemaString(false), false), None)),
              Seq("attributes"),
              false
            ),
            None
          )
        )
      )
    )
  }

  it should "parse any type" in {
    val yaml = """
      |schemas:
      |  User:
      |    type: object
      |    properties:
      |      anyValue: {}
      |    required:
      |      - anyValue""".stripMargin

    val res = parser
      .parse(yaml)
      .leftMap(err => err: Error)
      .flatMap(_.as[OpenapiComponent])

    res shouldBe Right(
      OpenapiComponent(
        Map(
          "User" -> OpenapiAnnotatedSchema(
            OpenapiSchemaObject(
              mutable.LinkedHashMap("anyValue" -> OpenapiAnnotatedSchema(OpenapiSchemaAny(false, AnyType.Any), None)),
              Seq("anyValue"),
              false
            ),
            None
          )
        )
      )
    )
  }

  it should "parse date, date-time and duration string formats" in {
    val yaml = """
      |schemas:
      |  Event:
      |    type: object
      |    properties:
      |      eventDate:
      |        type: string
      |        format: date
      |      createdAt:
      |        type: string
      |        format: date-time
      |      ttl:
      |        type: string
      |        format: duration
      |    required:
      |      - eventDate
      |      - createdAt
      |      - ttl""".stripMargin

    val res = parser
      .parse(yaml)
      .leftMap(err => err: Error)
      .flatMap(_.as[OpenapiComponent])

    res shouldBe Right(
      OpenapiComponent(
        Map(
          "Event" -> OpenapiAnnotatedSchema(
            OpenapiSchemaObject(
              mutable.LinkedHashMap(
                "eventDate" -> OpenapiAnnotatedSchema(OpenapiSchemaDate(false), None),
                "createdAt" -> OpenapiAnnotatedSchema(OpenapiSchemaDateTime(false), None),
                "ttl" -> OpenapiAnnotatedSchema(OpenapiSchemaDuration(false), None)
              ),
              Seq("eventDate", "createdAt", "ttl"),
              false
            ),
            None
          )
        )
      )
    )
  }

  it should "parse security schemes" in {
    val yaml =
      """
        |securitySchemes:
        |  httpAuthBearer:
        |    type: http
        |    scheme: bearer
        |  httpAuthBasic:
        |    type: http
        |    scheme: basic
        |  apiKeyHeader:
        |    type: apiKey
        |    in: header
        |    name: X-API-KEY
        |  apiKeyCookie:
        |    type: apiKey
        |    in: cookie
        |    name: api_key
        |  apiKeyQuery:
        |    type: apiKey
        |    in: query
        |    name: api-key""".stripMargin

    val res = parser
      .parse(yaml)
      .leftMap(err => err: Error)
      .flatMap(_.as[OpenapiComponent])

    res shouldBe Right(
      OpenapiComponent(
        Map(),
        Map(
          "httpAuthBearer" -> OpenapiSecuritySchemeBearerType,
          "httpAuthBasic" -> OpenapiSecuritySchemeBasicType,
          "apiKeyHeader" -> OpenapiSecuritySchemeApiKeyType("header", "X-API-KEY"),
          "apiKeyCookie" -> OpenapiSecuritySchemeApiKeyType("cookie", "api_key"),
          "apiKeyQuery" -> OpenapiSecuritySchemeApiKeyType("query", "api-key")
        )
      )
    )
  }

  it should "parse basic-response (array) yaml" in {
    // https://swagger.io/docs/specification/basic-structure/
    val yaml = """application/json:
                 |  schema:
                 |    type: array
                 |    items:
                 |      type: string
                 |      """.stripMargin

    val res = parser
      .parse(yaml)
      .leftMap(err => err: Error)
      .flatMap(_.as[Seq[OpenapiResponseContent]])

    res shouldBe Right(Seq(OpenapiResponseContent("application/json", OpenapiSchemaArray(OpenapiSchemaString(false), false))))
  }

  it should "parse array of object without properties yaml" in {
    // https://swagger.io/docs/specification/basic-structure/
    val yaml =
      """application/json:
        |  schema:
        |    type: array
        |    items:
        |      type: object
        |      """.stripMargin

    val res = parser
      .parse(yaml)
      .leftMap(err => err: Error)
      .flatMap(_.as[Seq[OpenapiResponseContent]])

    res shouldBe Right(
      Seq(
        OpenapiResponseContent(
          "application/json",
          OpenapiSchemaArray(OpenapiSchemaAny(false, AnyType.Object), false)
        )
      )
    )
  }

  it should "accept schema names and refs with underscores, hyphens, and dots while rejecting invalid names" in {
    Seq("pet-1", "pet.details", "pet_1").foreach { schemaName =>
      val yaml =
        s"""schemas:
           |  $schemaName:
           |    type: string
           |  ref_holder:
           |    $$ref: '#/components/schemas/$schemaName'
           |""".stripMargin
      val res = parser.parse(yaml).leftMap(err => err: Error).flatMap(_.as[OpenapiComponent])
      res.isRight shouldBe true
    }

    Seq("123pet", "bad name", "bad@name", "bad`name", "").foreach { invalidName =>
      val yaml =
        s"""schemas:
           |  "$invalidName":
           |    type: string
           |""".stripMargin
      val res = parser.parse(yaml).leftMap(err => err: Error).flatMap(_.as[OpenapiComponent])
      res.isLeft shouldBe true
    }

    Seq("#/components/schemas/123pet", "#/components/schemas/bad name", "#/components/schemas/bad@name").foreach { invalidRef =>
      val yaml = s"""$$ref: "$invalidRef""""
      val res = parser.parse(yaml).leftMap(err => err: Error).flatMap(_.as[OpenapiSchemaType.OpenapiSchemaRef])
      res.isLeft shouldBe true
    }

    // Parameter/header refs use validComponentKey and continue to accept leading digits while rejecting unsafe characters
    parser
      .parse("""$ref: "#/components/parameters/123-param"""")
      .leftMap(err => err: Error)
      .flatMap(_.as[OpenapiSchemaType.OpenapiSchemaRef])
      .isRight shouldBe true
    parser
      .parse("""$ref: "#/components/parameters/bad param"""")
      .leftMap(err => err: Error)
      .flatMap(_.as[OpenapiSchemaType.OpenapiSchemaRef])
      .isLeft shouldBe true
  }

}
