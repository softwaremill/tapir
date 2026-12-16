package sttp.tapir.server.netty.internal.reactivestreams

import io.netty.handler.codec.http.HttpContent
import org.reactivestreams.{Subscriber, Subscription}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.{FileRange, RangeValue}

import java.io.ByteArrayOutputStream
import java.io.File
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

  "publishes a range ending exactly at a chunk boundary" in {
    publish(Some(RangeValue(Some(0), Some(ChunkSize.toLong - 1), content.length.toLong))) shouldBe content.slice(0, ChunkSize)
  }

  "signals an error when the file cannot be opened" in {
    val missing = new File(Files.createTempDirectory("file-range-publisher").toFile, "missing.bin")
    val result = Promise[Throwable]()
    new FileRangePublisher(FileRange(missing), ChunkSize).subscribe(new Subscriber[HttpContent] {
      override def onSubscribe(s: Subscription): Unit = s.request(1)
      override def onNext(c: HttpContent): Unit = { c.release(); result.tryFailure(new IllegalStateException("Unexpected chunk")): Unit }
      override def onError(t: Throwable): Unit = result.trySuccess(t): Unit
      override def onComplete(): Unit = result.tryFailure(new IllegalStateException("Unexpected completion")): Unit
    })
    try Await.result(result.future, 5.seconds) shouldBe a[java.nio.file.NoSuchFileException]
    finally Files.delete(missing.getParentFile.toPath)
  }

  "cancelling before any request does not throw, even if the file cannot be opened" in {
    val missing = new File(Files.createTempDirectory("file-range-publisher").toFile, "missing.bin")
    try {
      var subscription: Subscription = null
      new FileRangePublisher(FileRange(missing), ChunkSize).subscribe(new Subscriber[HttpContent] {
        override def onSubscribe(s: Subscription): Unit = subscription = s
        override def onNext(c: HttpContent): Unit = c.release(): Unit
        override def onError(t: Throwable): Unit = ()
        override def onComplete(): Unit = ()
      })
      noException should be thrownBy subscription.cancel()
    } finally Files.delete(missing.getParentFile.toPath)
  }
}
