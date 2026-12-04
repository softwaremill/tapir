import java.io.File
import sbt.Logger
import scala.sys.process.{Process, ProcessLogger}

object VerifyExamplesCompileUsingScalaCli {
  def apply(log: Logger, examplesSrcPath: File): Unit = {
    val examples = FileUtils.listScalaFiles(examplesSrcPath)
    log.info(s"Found ${examples.size} examples")
    // scala-cli is a native binary, so it doesn't get the JVM options which set the agent (in CI) for sbt
    val userAgent = sys.props.get("coursier.http.agent").map(a => s"-Dcoursier.http.agent=$a").toList

    for (example <- examples) {
      log.info(s"Compiling: $example")
      val errorOutput = new StringBuilder
      val logger = ProcessLogger((o: String) => (), (e: String) => errorOutput.append(e + "\n"))
      try {
        // the outdated dependencies check fetches version listings from Maven Central, which rate-limits CI
        val result = Process(
          "scala-cli" :: userAgent ::: List("compile", "--suppress-outdated-dependency-warning", example.toFile.getAbsolutePath),
          examplesSrcPath
        ).!(logger)
        if (result != 0) {
          throw new Exception(s"""Compiling $example failed.\n$errorOutput""".stripMargin)
        }
      } finally {
        Process(List("scala-cli", "clean", example.toFile.getAbsolutePath), examplesSrcPath).!
      }
    }
  }
}
