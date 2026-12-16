package sttp.tapir.server.netty.internal.reactivestreams

import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.{DefaultHttpContent, HttpContent}
import org.reactivestreams.{Publisher, Subscriber, Subscription}
import sttp.tapir.FileRange

import java.nio.ByteBuffer
import java.nio.channels.{AsynchronousFileChannel, CompletionHandler}
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.util.control.NonFatal

/** A Reactive Streams publisher which emits chunks of HttpContent read from a given file.
  */
class FileRangePublisher(fileRange: FileRange, chunkSize: Int) extends Publisher[HttpContent] {
  override def subscribe(subscriber: Subscriber[? >: HttpContent]): Unit = {
    if (subscriber == null) throw new NullPointerException("Subscriber cannot be null")
    val subscription = new FileRangeSubscription(subscriber, fileRange, chunkSize)
    subscriber.onSubscribe(subscription)
  }

  private class FileRangeSubscription(subscriber: Subscriber[? >: HttpContent], fileRange: FileRange, chunkSize: Int) extends Subscription {
    // opened on the first read; null before that and after closing
    private val channel = new AtomicReference[AsynchronousFileChannel](null)
    private val demand = new AtomicLong(0L)
    // [start, end) bounds of the bytes to send; suffix ranges (`bytes=-n`) are resolved by `startAndEnd`
    private val (start, end) = fileRange.range.flatMap(_.startAndEnd).getOrElse((0L, Long.MaxValue))
    private val position = new AtomicLong(start)
    private val buffer: ByteBuffer = ByteBuffer.allocate(chunkSize)
    private val isCompleted = new AtomicBoolean(false)
    private val readingInProgress = new AtomicBoolean(false)

    override def request(n: Long): Unit = {
      if (n <= 0) subscriber.onError(new IllegalArgumentException("§3.9: n must be greater than 0"))
      else {
        demand.addAndGet(n)
        readNextChunkIfNeeded()
      }
    }

    /** Can be called multiple times by request(n), or concurrently by channel.read() callback. The readingInProgress check ensures that
      * calls are serialized. A channel.read() operation will be started only if another isn't running. This method is non-blocking.
      */
    private def readNextChunkIfNeeded(): Unit = {
      if (demand.get() > 0 && !isCompleted.get() && readingInProgress.compareAndSet(false, true)) {
        val pos = position.get()
        if (pos >= end) complete()
        else
          openChannel() match {
            case Left(e) =>
              isCompleted.set(true)
              subscriber.onError(e)
            case Right(ch) => read(ch, pos)
          }
      }
    }

    /** Only called while readingInProgress is held. */
    private def openChannel(): Either[Throwable, AsynchronousFileChannel] = {
      val existing = channel.get()
      if (existing != null) Right(existing)
      else
        try {
          val opened = AsynchronousFileChannel.open(fileRange.file.toPath(), StandardOpenOption.READ)
          channel.set(opened)
          // cancel() might have run before the channel was set
          if (isCompleted.get()) closeChannel()
          Right(opened)
        } catch { case NonFatal(e) => Left(e) }
    }

    private def read(ch: AsynchronousFileChannel, pos: Long): Unit = {
      buffer.clear()
      buffer.limit(Math.min(chunkSize.toLong, end - pos).toInt)
      // Async call, so readNextChunkIfNeeded() finishes immediately after firing this
      ch.read(
        buffer,
        pos,
        null,
        new CompletionHandler[Integer, Void] {
          override def completed(bytesRead: Integer, attachment: Void): Unit = {
            if (bytesRead == -1) complete()
            else {
              // The buffer is modified only by one thread at a time, because only one channel.read()
              // is running at a time, and because buffer.clear() calls before the read are guarded
              // by readingInProgress.compareAndSet.
              buffer.flip()
              val bytes = new Array[Byte](bytesRead)
              buffer.get(bytes)
              val newPos = position.addAndGet(bytesRead.toLong)
              subscriber.onNext(new DefaultHttpContent(Unpooled.wrappedBuffer(bytes)))
              if (newPos >= end) complete()
              else {
                demand.decrementAndGet()
                readingInProgress.set(false)
                // Either this call, or a call from request(n) will win the race to
                // actually start a new read.
                readNextChunkIfNeeded()
              }
            }
          }

          override def failed(exc: Throwable, attachment: Void): Unit = {
            cancel()
            subscriber.onError(exc)
          }
        }
      )
    }

    private def complete(): Unit = {
      cancel()
      subscriber.onComplete()
    }

    override def cancel(): Unit = {
      isCompleted.set(true)
      closeChannel()
    }

    private def closeChannel(): Unit = {
      val ch = channel.getAndSet(null)
      if (ch != null)
        try ch.close()
        catch { case NonFatal(_) => () }
    }
  }
}
