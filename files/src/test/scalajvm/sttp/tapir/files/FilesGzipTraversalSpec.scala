package sttp.tapir.files

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.monad.IdentityMonad
import sttp.shared.Identity
import sttp.tapir.FileRange

import java.nio.file.{Files => JFiles, Path}

class FilesGzipTraversalSpec extends AnyFlatSpec with Matchers {

  /** Creates `parent/root` (the system path, with an `index.html`) and `parent/root.gz`, `parent/secret.gz` (outside of it). */
  private def withDirs[T](f: (Path, Path) => T): T = {
    // Files.get compares against the root's real path; the temp dir may be a symlink (e.g. on macOS)
    val parent = JFiles.createTempDirectory("tapir-files-gzip").toRealPath()
    val root = JFiles.createDirectory(parent.resolve("root"))
    val index = JFiles.write(root.resolve("index.html"), "index".getBytes)
    val rootGz = JFiles.write(parent.resolve("root.gz"), "root".getBytes)
    val secretGz = JFiles.write(parent.resolve("secret.gz"), "secret".getBytes)
    try f(root, secretGz)
    finally List(secretGz, rootGz, index, root, parent).foreach(JFiles.delete)
  }

  private def getGzipped(root: Path, path: List[String]) =
    Files.get[Identity](root.toString, FilesOptions.default.withUseGzippedIfAvailable)(IdentityMonad)(
      StaticInput(path, None, None, None, List("gzip"))
    )

  "Files.get" should "not serve a pre-gzipped file outside of the system path, given an absolute path segment" in {
    withDirs { (root, secretGz) =>
      getGzipped(root, List(secretGz.toString.stripSuffix(".gz"))) shouldBe Left(StaticErrorOutput.NotFound)
    }
  }

  it should "not serve a pre-gzipped file outside of the system path, given a '..' segment" in {
    withDirs { (root, _) =>
      getGzipped(root, List("..", "secret")) shouldBe Left(StaticErrorOutput.NotFound)
    }
  }

  it should "serve the index file instead of the pre-gzipped sibling of the system path, given an empty path" in {
    withDirs { (root, _) =>
      getGzipped(root, Nil) match {
        case Right(found: StaticOutput.Found[_]) =>
          found.body shouldBe FileRange(root.resolve("index.html").toFile)
          found.contentEncoding shouldBe None
        case other => fail(s"Expected the index file, got: $other")
      }
    }
  }
}
