package sttp.tapir.codegen

import sttp.tapir.codegen.dedup.PackageReuseContext
import sttp.tapir.codegen.testutils.CompileCheckTestBase

class ValidationGeneratorSpec extends CompileCheckTestBase {

  private val optionalNumericParamsYaml =
    """openapi: 3.1.0
      |info:
      |  title: paging
      |  version: '1.0'
      |paths:
      |  /things:
      |    get:
      |      parameters:
      |        - name: page
      |          in: query
      |          required: false
      |          schema:
      |            type: integer
      |            default: 0
      |            minimum: 0
      |        - name: offset
      |          in: query
      |          schema:
      |            type: integer
      |            format: int64
      |            minimum: 0
      |            maximum: 1000
      |        - name: limit
      |          in: query
      |          required: true
      |          schema:
      |            type: integer
      |            minimum: 1
      |      responses:
      |        '200':
      |          description: ok
      |""".stripMargin

  it should "generate validators for optional numeric parameters" in {
    val doc = TestHelpers.parseYamlDocument(optionalNumericParamsYaml).fold(err => fail(err.getMessage), identity)
    val files = RootGenerator
      .generateObjects(
        doc,
        "sttp.tapir.generated",
        "TapirGeneratedEndpoints",
        targetScala3 = isScala3,
        useHeadTagForObjectNames = false,
        jsonSerdeLib = "circe",
        xmlSerdeLib = "none",
        validateNonDiscriminatedOneOfs = true,
        maxSchemasPerFile = 400,
        streamingImplementation = "fs2",
        generateEndpointTypes = false,
        generateValidators = true,
        useCustomJsoniterSerdes = true,
        packageReuse = PackageReuseContext.none,
        seperateFilesForModels = false,
        alwaysGenerateParamSupport = false
      )
      .allFiles
    val generated = files("TapirGeneratedEndpoints")

    // `Validator.min` takes an implicit `Numeric`, so it has to be applied explicitly to the content of the option
    generated should include("ot.map(Validator.min[Int](0, exclusive = false).apply(_))")
    generated should include(
      "ot.map(Validator.all(Validator.max[Long](1000, exclusive = false), Validator.min[Long](0, exclusive = false)).apply(_))"
    )
    // a required parameter is validated directly
    generated should include("""query[Int]("limit").validate(Validator.min(1, exclusive = false))""")
    // the endpoints import the schemas, so these need to be compiled together
    (files("TapirGeneratedEndpointsSchemas") + "\n" + generated).shouldCompile()
  }
}
