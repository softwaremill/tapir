package sttp.tapir.server.netty.internal.reactivestreams

import io.netty.handler.codec.http.HttpContent
import org.reactivestreams.{Subscriber, Subscription}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.{FileRange, RangeValue}

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import scala.concurrent.duration._
import scala.concurrent.{Await, Promise}

class FileRangePublisherTest extends AnyFreeSpec with Matchers {
  private val ChunkSize = 16
  private val content: Array[Byte] = Array.tabulate(100)(_.toByte)

  /** Collects the published bytes; fails if the stream emits more chunks than a correct publisher could, instead of looping forever. */
  private def publish(range: Option[RangeValue]): Array[Byte] = {
    val file = Files.createTempFile("file-range-publisher", ".bin")
    try {
      Files.write(file, content)
      val result = Promise[Array[Byte]]()
      new FileRangePublisher(FileRange(file.toFile, range), ChunkSize).subscribe(new Subscriber[HttpContent] {
        private var subscription: Subscription = null
        private var chunks = 0
        private val out = new ByteArrayOutputStream()

        override def onSubscribe(s: Subscription): Unit = { subscription = s; s.request(1) }
        override def onNext(c: HttpContent): Unit = {
          chunks += 1
          c.content().readBytes(out, c.content().readableBytes())
          c.release()
          if (chunks > content.length) {
            subscription.cancel()
            result.tryFailure(new IllegalStateException(s"Stream did not complete after $chunks chunks")): Unit
          } else subscription.request(1)
        }
        override def onError(t: Throwable): Unit = result.tryFailure(t): Unit
        override def onComplete(): Unit = result.trySuccess(out.toByteArray): Unit
      })
      Await.result(result.future, 5.seconds)
    } finally Files.delete(file)
  }

  private def range(start: Option[Long], end: Option[Long]) = Some(RangeValue(start, end, content.length.toLong))

  "publishes the whole file when there is no range" in {
    publish(None) shouldBe content
  }

  "publishes a single-byte range at the start of the file" in {
    publish(range(Some(0), Some(0))) shouldBe content.slice(0, 1)
  }

  "publishes a bounded range spanning multiple chunks, ending before the end of the file" in {
    publish(range(Some(5), Some(40))) shouldBe content.slice(5, 41)
  }

  "publishes a range ending exactly at a chunk boundary" in {
    publish(range(Some(0), Some(ChunkSize.toLong - 1))) shouldBe content.slice(0, ChunkSize)
  }

  "publishes an open-ended range" in {
    publish(range(Some(90), None)) shouldBe content.slice(90, 100)
  }

  "publishes a suffix range" in {
    publish(range(None, Some(5))) shouldBe content.slice(95, 100)
  }
}
