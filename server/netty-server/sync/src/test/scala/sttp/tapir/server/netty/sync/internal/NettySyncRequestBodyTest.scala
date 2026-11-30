package sttp.tapir.server.netty.sync.internal

import io.netty.buffer.Unpooled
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
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.util.{Failure, Try}

class NettySyncRequestBodyTest extends AnyFreeSpec with Matchers:

  "publisherToMultipart releases the chunk which exceeds the max length" in {
    val publisher = new ControlledPublisher
    val tooLong = new DefaultHttpContent(Unpooled.copiedBuffer("x" * 100, StandardCharsets.UTF_8))

    supervised:
      val result = fork(Try(publisherToMultipart(publisher, maxBytes = 10L)))
      publisher.awaitSubscriber().onNext(tooLong)

      result.join() should matchPattern { case Failure(_: StreamMaxLengthExceededException) => }
      tooLong.refCnt() shouldBe 0
  }

  private def publisherToMultipart(publisher: Publisher[HttpContent], maxBytes: Long) =
    val request = new DefaultStreamedHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/", publisher)
    request.headers().set(HttpHeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=b")
    val ctx = new EmbeddedChannel(new ChannelInboundHandlerAdapter).pipeline().firstContext()
    val body = new NettySyncRequestBody(_ => fail(), _ => (), None, None)
    body.publisherToMultipart(request, NettyServerRequest(request, ctx), RawBodyType.MultipartBody(Map.empty, None), Some(maxBytes))

  /** A publisher whose elements are sent by the test, through the subscriber returned by [[awaitSubscriber]]. */
  private class ControlledPublisher extends Publisher[HttpContent]:
    private val subscriber = new CompletableFuture[Subscriber[? >: HttpContent]]()

    override def subscribe(s: Subscriber[? >: HttpContent]): Unit =
      s.onSubscribe(new Subscription:
        override def request(n: Long): Unit = ()
        override def cancel(): Unit = ()
      )
      subscriber.complete(s): Unit

    def awaitSubscriber(): Subscriber[? >: HttpContent] = subscriber.get(5, TimeUnit.SECONDS)
