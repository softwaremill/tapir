package sttp.tapir.codegen

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.codegen.openapi.models.OpenapiModels.{OpenapiDocument, OpenapiRequestBodyDefn, OpenapiResponseDef}
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType
import sttp.tapir.codegen.openapi.models.OpenapiSchemaType.{
  OpenapiSchemaArray,
  OpenapiSchemaConstantString,
  OpenapiSchemaEnum,
  OpenapiSchemaMap,
  OpenapiSchemaObject,
  OpenapiSchemaOneOf,
  OpenapiSchemaRef
}

class InlineSchemaHoisterSpec extends AnyFlatSpec with Matchers {

  private def parse(yaml: String): OpenapiDocument = YamlParser.parseFile(yaml).fold(err => fail(err.getMessage), identity)
  private def hoist(yaml: String): OpenapiDocument = InlineSchemaHoister.hoist(parse(yaml))
  private def schemasOf(doc: OpenapiDocument): Map[String, OpenapiSchemaType] = doc.components.toSeq.flatMap(_.schemas).toMap
  private def ref(name: String, nullable: Boolean = false): OpenapiSchemaRef =
    OpenapiSchemaRef.nullableInline(s"#/components/schemas/$name", nullable)
  private def objectAt(schemas: Map[String, OpenapiSchemaType], name: String): OpenapiSchemaObject = schemas(name) match {
    case o: OpenapiSchemaObject => o
    case other                  => fail(s"Expected $name to be an object, but found $other")
  }
  // the schemas of the bodies of the first endpoint: of the request, and of the responses by status code
  private def bodiesOf(doc: OpenapiDocument): (Seq[OpenapiSchemaType], Map[String, OpenapiSchemaType]) = {
    val method = doc.paths.head.methods.head
    val request = method.requestBody.toSeq.flatMap {
      case defn: OpenapiRequestBodyDefn => defn.content.map(_.schema)
      case other                        => fail(s"Expected the request body to have been resolved, but found $other")
    }
    val responses = method.responses.map {
      case defn: OpenapiResponseDef => defn.code -> defn.content.head.schema
      case other                    => fail(s"Expected the response to have been resolved, but found $other")
    }.toMap
    (request, responses)
  }

  private val orderYaml =
    """openapi: 3.1.0
      |info:
      |  title: orders
      |  version: '1.0'
      |paths: {}
      |components:
      |  schemas:
      |    Order:
      |      type: object
      |      required:
      |        - status
      |        - lines
      |      properties:
      |        id:
      |          type: string
      |        status:
      |          type: string
      |          enum:
      |            - open
      |            - closed
      |        customer:
      |          type: object
      |          nullable: true
      |          properties:
      |            name:
      |              type: string
      |            kind:
      |              type: string
      |              enum:
      |                - person
      |                - company
      |        lines:
      |          type: array
      |          items:
      |            type: object
      |            properties:
      |              sku:
      |                type: string
      |        attributes:
      |          type: object
      |          additionalProperties:
      |            type: string
      |            enum:
      |              - a
      |              - b
      |        payment:
      |          oneOf:
      |            - $ref: '#/components/schemas/Card'
      |            - $ref: '#/components/schemas/Cash'
      |    Card:
      |      type: object
      |      properties:
      |        number:
      |          type: string
      |    Cash:
      |      type: object
      |      properties:
      |        amount:
      |          type: integer
      |""".stripMargin

  "InlineSchemaHoister" should "name the schemas declared inline in a schema after the path to them" in {
    val schemas = schemasOf(hoist(orderYaml))

    schemas.keySet shouldBe Set(
      "Order",
      "Card",
      "Cash",
      "OrderStatus",
      "OrderCustomer",
      "OrderCustomerKind",
      "OrderLinesItem",
      "OrderAttributesItem",
      "OrderPayment"
    )

    val order = objectAt(schemas, "Order")
    order.properties.keys.toSeq shouldBe Seq("id", "status", "customer", "lines", "attributes", "payment")
    order.properties("status").`type` shouldBe ref("OrderStatus")
    order.properties("lines").`type` should matchPattern { case OpenapiSchemaArray(items, _, _, _) if items == ref("OrderLinesItem") => }
    order.properties("attributes").`type` should matchPattern {
      case OpenapiSchemaMap(items, _, _) if items == ref("OrderAttributesItem") =>
    }
    order.properties("payment").`type` shouldBe ref("OrderPayment")

    schemas("OrderStatus") shouldBe OpenapiSchemaEnum(
      "string",
      Seq(OpenapiSchemaConstantString("open"), OpenapiSchemaConstantString("closed")),
      nullable = false
    )
    objectAt(schemas, "OrderLinesItem").properties.keys.toSeq shouldBe Seq("sku")
    schemas("OrderPayment") shouldBe OpenapiSchemaOneOf(Seq(ref("Card"), ref("Cash")), None)
    // inline declarations are hoisted at any depth
    objectAt(schemas, "OrderCustomer").properties("kind").`type` shouldBe ref("OrderCustomerKind")
  }

  it should "keep the nullability of an inline declaration on the reference to it" in {
    val schemas = schemasOf(hoist(orderYaml))
    objectAt(schemas, "Order").properties("customer").`type` shouldBe ref("OrderCustomer", nullable = true)
    objectAt(schemas, "OrderCustomer").nullable shouldBe true
  }

  it should "leave a document without inline declarations as it was, and be idempotent" in {
    val hoisted = hoist(orderYaml)
    InlineSchemaHoister.hoist(hoisted) shouldBe hoisted

    val withoutInlineDeclarations = parse(
      """openapi: 3.1.0
        |info:
        |  title: payments
        |  version: '1.0'
        |paths:
        |  /payments:
        |    get:
        |      responses:
        |        '200':
        |          description: the payments
        |          content:
        |            application/json:
        |              schema:
        |                type: array
        |                items:
        |                  $ref: '#/components/schemas/Payment'
        |components:
        |  schemas:
        |    Payment:
        |      type: object
        |      properties:
        |        amount:
        |          type: integer
        |        tags:
        |          type: array
        |          items:
        |            type: string
        |""".stripMargin
    )
    InlineSchemaHoister.hoist(withoutInlineDeclarations) shouldBe withoutInlineDeclarations
  }

  it should "name the bodies of requests and responses after the endpoint" in {
    val doc = hoist(
      """openapi: 3.1.0
        |info:
        |  title: pets
        |  version: '1.0'
        |paths:
        |  /pets:
        |    post:
        |      operationId: createPet
        |      requestBody:
        |        content:
        |          application/json:
        |            schema:
        |              type: object
        |              properties:
        |                name:
        |                  type: string
        |      responses:
        |        '200':
        |          description: created
        |          content:
        |            application/json:
        |              schema:
        |                type: array
        |                items:
        |                  type: object
        |                  properties:
        |                    id:
        |                      type: string
        |        '400':
        |          description: invalid
        |          content:
        |            application/json:
        |              schema:
        |                type: object
        |                properties:
        |                  message:
        |                    type: string
        |        '404':
        |          $ref: '#/components/responses/NotFound'
        |components:
        |  responses:
        |    NotFound:
        |      description: not found
        |      content:
        |        application/json:
        |          schema:
        |            type: object
        |            properties:
        |              message:
        |                type: string
        |""".stripMargin
    )
    // the error responses declare the same schema, and so share it
    schemasOf(doc).keySet shouldBe Set("CreatePetRequest", "CreatePetResponseItem", "CreatePetErr")
    val (request, responses) = bodiesOf(doc)
    request shouldBe Seq(ref("CreatePetRequest"))
    responses("200") should matchPattern { case OpenapiSchemaArray(items, _, _, _) if items == ref("CreatePetResponseItem") => }
    responses("400") shouldBe ref("CreatePetErr")
    responses("404") shouldBe ref("CreatePetErr")
  }

  it should "tell apart differing bodies of an endpoint by their status codes" in {
    val doc = hoist(
      """openapi: 3.1.0
        |info:
        |  title: pets
        |  version: '1.0'
        |paths:
        |  /pets:
        |    get:
        |      responses:
        |        '200':
        |          description: found
        |          content:
        |            application/json:
        |              schema:
        |                type: object
        |                properties:
        |                  name:
        |                    type: string
        |        '202':
        |          description: still looking
        |          content:
        |            application/json:
        |              schema:
        |                type: object
        |                properties:
        |                  retryAfter:
        |                    type: integer
        |""".stripMargin
    )
    schemasOf(doc).keySet shouldBe Set("GetPetsResponse200", "GetPetsResponse202")
    val (_, responses) = bodiesOf(doc)
    responses("200") shouldBe ref("GetPetsResponse200")
    responses("202") shouldBe ref("GetPetsResponse202")
  }

  // an endpoint for which the request, the successful response and the error response each declare an object inline
  private def bodiesYaml(contentType: String, directives: Seq[String] = Nil) = {
    val declaredDirectives =
      if (directives.isEmpty) ""
      else ("      x-tapir-codegen-directives:" +: directives.map("        - " + _)).mkString("\n")
    s"""openapi: 3.1.0
       |info:
       |  title: reports
       |  version: '1.0'
       |paths:
       |  /reports:
       |    post:
       |      operationId: createReport
       |$declaredDirectives
       |      requestBody:
       |        content:
       |          $contentType:
       |            schema:
       |              type: object
       |              properties:
       |                name:
       |                  type: string
       |      responses:
       |        '200':
       |          description: created
       |          content:
       |            $contentType:
       |              schema:
       |                type: object
       |                properties:
       |                  id:
       |                    type: string
       |        '400':
       |          description: invalid
       |          content:
       |            $contentType:
       |              schema:
       |                type: object
       |                properties:
       |                  message:
       |                    type: string
       |""".stripMargin
  }

  it should "only hoist the schema of a body if the type of the body is derived from it" in {
    def hoisted(contentType: String, directives: String*): Set[String] = schemasOf(hoist(bodiesYaml(contentType, directives))).keySet
    val (request, response, err) = ("CreateReportRequest", "CreateReportResponse", "CreateReportErr")

    hoisted("application/json") shouldBe Set(request, response, err)
    hoisted("application/json", "json-body-as-string") shouldBe Set.empty
    // text is a string, whatever its schema
    hoisted("text/plain") shouldBe Set.empty
    // any other content type is streamed unless it's an error, and the schema of a streamed body is used
    hoisted("text/csv") shouldBe Set(request, response)
    hoisted("text/csv", "force-eager") shouldBe Set.empty
    hoisted("text/csv", "force-req-body-eager") shouldBe Set(response)
    hoisted("text/csv", "force-resp-body-eager") shouldBe Set(request)
    hoisted("text/plain", "force-streaming") shouldBe Set(request, response)
  }

  it should "leave the schema of a body as it was if the type of the body isn't derived from it" in {
    val yaml = bodiesYaml("text/plain")
    val (request, responses) = bodiesOf(hoist(yaml))
    val (originalRequest, originalResponses) = bodiesOf(parse(yaml))
    request shouldBe originalRequest
    responses shouldBe originalResponses
    request.head shouldBe a[OpenapiSchemaObject]
  }

  private def conflictingYaml(declaredValues: String) =
    s"""openapi: 3.1.0
       |info:
       |  title: orders
       |  version: '1.0'
       |paths: {}
       |components:
       |  schemas:
       |    Order:
       |      type: object
       |      properties:
       |        status:
       |          type: string
       |          enum:
       |            - open
       |            - closed
       |    OrderStatus:
       |      type: string
       |      enum:
       |$declaredValues
       |""".stripMargin

  it should "share a declared schema that is the same as the inline declaration which would take its name" in {
    val schemas = schemasOf(hoist(conflictingYaml("        - open\n        - closed")))
    schemas.keySet shouldBe Set("Order", "OrderStatus")
    objectAt(schemas, "Order").properties("status").`type` shouldBe ref("OrderStatus")
  }

  it should "share a declared schema which itself declares a schema inline" in {
    val schemas = schemasOf(
      hoist(
        """openapi: 3.1.0
          |info:
          |  title: orders
          |  version: '1.0'
          |paths: {}
          |components:
          |  schemas:
          |    Order:
          |      type: object
          |      properties:
          |        customer:
          |          type: object
          |          properties:
          |            address:
          |              type: object
          |              properties:
          |                city:
          |                  type: string
          |    OrderCustomer:
          |      type: object
          |      properties:
          |        address:
          |          type: object
          |          properties:
          |            city:
          |              type: string
          |""".stripMargin
      )
    )
    schemas.keySet shouldBe Set("Order", "OrderCustomer", "OrderCustomerAddress")
    objectAt(schemas, "Order").properties("customer").`type` shouldBe ref("OrderCustomer")
    objectAt(schemas, "OrderCustomer").properties("address").`type` shouldBe ref("OrderCustomerAddress")
  }

  it should "fail if the name of an inline declaration is taken by a different schema" in {
    val thrown = the[IllegalArgumentException] thrownBy hoist(conflictingYaml("        - pending"))
    thrown.getMessage should include("Order/status")
    thrown.getMessage should include("'OrderStatus'")
  }
}
