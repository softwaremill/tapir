package sttp.tapir.server.netty.sync.internal

import io.netty.buffer.{ByteBuf, Unpooled}
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.http.*
import org.playframework.netty.http.DefaultStreamedHttpRequest
import org.reactivestreams.{Publisher, Subscriber, Subscription}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ox.{fork, supervised}
import sttp.capabilities.StreamMaxLengthExceededException
import sttp.tapir.RawBodyType
import sttp.tapir.server.netty.NettyServerRequest

import java.nio.charset.StandardCharsets
import java.util.concurrent.{CompletableFuture, CountDownLatch, TimeUnit}
import scala.util.{Failure, Try}

class NettySyncRequestBodyTest extends AnyFreeSpec with Matchers:

  "publisherToMultipart releases the chunk which exceeds the max length, and chunks arriving after cancellation" in {
    val publisher = new ControlledPublisher
    val tooLong = newChunk("x" * 100)
    val late = newChunk("y")

    supervised:
      val result = fork(Try(publisherToMultipart(publisher, Some(10L))))
      val subscriber = publisher.awaitRequested()
      subscriber.onNext(tooLong)
      publisher.awaitCancelled()
      subscriber.onNext(late)

      result.join() should matchPattern { case Failure(_: StreamMaxLengthExceededException) => }
      tooLong.refCnt() shouldBe 0
      late.refCnt() shouldBe 0
  }

  "publisherToMultipart releases chunks buffered when the publisher fails" in {
    val publisher = new ControlledPublisher
    val errorDelivered = new CountDownLatch(1)
    // keeps the flow busy with the first chunk, until the error arrives; the second chunk stays buffered
    val first = new DefaultHttpContent(Unpooled.copiedBuffer("--b\r\n", StandardCharsets.UTF_8)):
      override def content(): ByteBuf =
        errorDelivered.await(5, TimeUnit.SECONDS): Unit
        super.content()
    val buffered = newChunk("x")
    val error = new RuntimeException("boom")

    supervised:
      val result = fork(Try(publisherToMultipart(publisher, None)))
      val subscriber = publisher.awaitRequested()
      subscriber.onNext(first)
      subscriber.onNext(buffered)
      subscriber.onError(error)
      errorDelivered.countDown()

      result.join() shouldBe Failure(error)
      first.refCnt() shouldBe 0
      buffered.refCnt() shouldBe 0
  }

  private def newChunk(s: String): HttpContent = new DefaultHttpContent(Unpooled.copiedBuffer(s, StandardCharsets.UTF_8))

  private def publisherToMultipart(publisher: Publisher[HttpContent], maxBytes: Option[Long]) =
    val request = new DefaultStreamedHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/", publisher)
    request.headers().set(HttpHeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=b")
    val ctx = new EmbeddedChannel(new ChannelInboundHandlerAdapter).pipeline().firstContext()
    val body = new NettySyncRequestBody(_ => fail(), _ => (), None, None)
    body.publisherToMultipart(request, NettyServerRequest(request, ctx), RawBodyType.MultipartBody(Map.empty, None), maxBytes)

  /** A publisher whose elements are sent by the test, through the subscriber returned by [[awaitRequested]]. */
  private class ControlledPublisher extends Publisher[HttpContent]:
    private val subscriber = new CompletableFuture[Subscriber[? >: HttpContent]]()
    private val requested = new CountDownLatch(1)
    private val cancelled = new CountDownLatch(1)

    override def subscribe(s: Subscriber[? >: HttpContent]): Unit =
      s.onSubscribe(new Subscription:
        override def request(n: Long): Unit = requested.countDown()
        override def cancel(): Unit = cancelled.countDown()
      )
      subscriber.complete(s): Unit

    def awaitRequested(): Subscriber[? >: HttpContent] =
      requested.await(5, TimeUnit.SECONDS) shouldBe true
      subscriber.get(5, TimeUnit.SECONDS)

    def awaitCancelled(): Unit = (cancelled.await(5, TimeUnit.SECONDS) shouldBe true): Unit
