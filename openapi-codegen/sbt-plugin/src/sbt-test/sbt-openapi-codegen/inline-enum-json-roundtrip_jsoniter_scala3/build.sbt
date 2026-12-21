lazy val root = (project in file("."))
  .enablePlugins(OpenapiCodegenPlugin)
  .settings(
    scalaVersion := "3.3.9",
    version := "0.1",
    openapiJsonSerdeLib := "jsoniter",
    openapiXmlSerdeLib := "none",
    openapiUseCustomJsoniterSerdes := false,
    openapiGenerateEndpointTypes := true
  )

val jsoniterScalaVersion = "2.45.0"
val tapirVersion = "1.11.16"
libraryDependencies ++= Seq(
  "com.softwaremill.sttp.tapir" %% "tapir-jsoniter-scala" % tapirVersion,
  "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core" % jsoniterScalaVersion,
  "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterScalaVersion % "compile-internal",
  "org.scalatest" %% "scalatest" % "3.2.19" % Test
)
