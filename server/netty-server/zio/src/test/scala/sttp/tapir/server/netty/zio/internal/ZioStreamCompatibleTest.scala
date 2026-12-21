package sttp.tapir.server.netty.zio.internal

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.{FileRange, RangeValue}
import zio.{Chunk, Runtime, Unsafe}

import java.io.RandomAccessFile
import java.nio.file.Files

class ZioStreamCompatibleTest extends AnyFreeSpec with Matchers {
  "reads a range starting past 2 GiB" in {
    val fileSize = 3L * 1024 * 1024 * 1024
    val offset = 3000000000L
    val marker = Array[Byte](1, 2, 3, 4, 5, 6, 7, 8)
    // sparse, so it takes almost no disk space
    val file = Files.createTempFile("zio-stream-compatible", ".bin")
    try {
      val raf = new RandomAccessFile(file.toFile, "rw")
      try {
        raf.setLength(fileSize)
        raf.seek(offset)
        raf.write(marker)
      } finally raf.close()

      val range = RangeValue(Some(offset), Some(offset + 3), fileSize)
      val stream = ZioStreamCompatible(Runtime.default).fromFile(FileRange(file.toFile, Some(range)), 8192)
      val bytes = Unsafe.unsafe { implicit u =>
        Runtime.default.unsafe.run(stream.runCollect.timeout(zio.Duration.fromSeconds(5))).getOrThrowFiberFailure()
      }
      bytes shouldBe Some(Chunk.fromArray(marker.take(4)))
    } finally Files.delete(file)
  }
}
