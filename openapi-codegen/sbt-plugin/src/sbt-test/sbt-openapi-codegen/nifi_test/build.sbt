lazy val root = (project in file("."))
  .enablePlugins(OpenapiCodegenPlugin)
  .settings(
    scalaVersion := "2.13.18",
    version := "0.1",
    openapiStreamingImplementation := "pekko",
    openapiGenerateEndpointTypes := true,
    openapiSeperateFilesForModels := true,
    openapiMaxSchemasPerFile := 493 // +93 from when inline schema definitions got included in the count on the split logic
  )

val tapirVersion = "1.13.13"
val catsXmlVersion = "0.0.20"
libraryDependencies ++= Seq(
  "com.softwaremill.sttp.tapir" %% "tapir-json-circe" % tapirVersion,
  "com.softwaremill.sttp.tapir" %% "tapir-openapi-docs" % tapirVersion,
  "com.softwaremill.sttp.tapir" %% "tapir-pekko-http-server" % tapirVersion,
  "com.softwaremill.sttp.tapir" %% "tapir-sttp-client" % tapirVersion,
  "com.softwaremill.sttp.apispec" %% "openapi-circe-yaml" % "0.11.10",
  "com.softwaremill.sttp.client3" %% "http4s-backend" % "3.11.0",
  "io.circe" %% "circe-generic" % "0.14.17",
  "com.beachape" %% "enumeratum" % "1.9.9",
  "com.beachape" %% "enumeratum-circe" % "1.9.9",
  "com.github.geirolz" %% "cats-xml" % catsXmlVersion,
  "com.github.geirolz" %% "cats-xml-generic" % catsXmlVersion,
  "org.scalatest" %% "scalatest" % "3.2.20" % Test,
  "com.softwaremill.sttp.tapir" %% "tapir-sttp-stub-server" % tapirVersion % Test
)

import scala.io.Source
import scala.util.Using

TaskKey[Unit]("check") := {
  def check(generatedFileName: String, expectedFileName: String) = {
    val generatedCode =
      Using(Source.fromFile(s"${sourceManaged.value}/main/sbt-openapi-codegen/$generatedFileName"))(_.getLines.mkString("\n")).get
    val expectedCode = Using(Source.fromFile(expectedFileName))(_.getLines.mkString("\n")).get
    val generatedTrimmed =
      generatedCode.linesIterator.zipWithIndex.filterNot(_._1.isBlank).map { case (a, i) => a.trim -> i }.toSeq
    val expectedTrimmed = expectedCode.linesIterator.filterNot(_.isBlank).map(_.trim).toSeq
    generatedTrimmed.zip(expectedTrimmed).foreach { case ((a, i), b) =>
      if (a != b) sys.error(s"Generated code in file $generatedCode did not match (expected '$b' on line $i, found '$a')")
    }
    if (generatedTrimmed.size != expectedTrimmed.size)
      sys.error(s"expected ${expectedTrimmed.size} non-empty lines in ${generatedFileName}, found ${generatedTrimmed.size}")
  }

  Seq(
    "TapirGeneratedEndpoints.scala" -> "Expected.scala.txt",
    "TapirGeneratedEndpointsJsonSerdes.scala" -> "ExpectedJsonSerdes.scala.txt",
    "TapirGeneratedEndpointsSchemas1.scala" -> "ExpectedSchemas.scala.txt",
    "TapirGeneratedEndpointsXmlSerdes.scala" -> "ExpectedXmlSerdes.scala.txt",
    "models/ProcessGroupDTO.scala" -> "ExpectedProcessGroupDTO.scala.txt",
    "models/package.scala" -> "ExpectedModelPackage.scala.txt"
  ).foreach { case (generated, expected) => check(generated, expected) }
  ()
}
