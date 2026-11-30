package sttp.tapir.server.netty.sync.internal

import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.*
import org.playframework.netty.http.DefaultStreamedHttpRequest
import org.reactivestreams.{Publisher, Subscriber, Subscription}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import sttp.capabilities.StreamMaxLengthExceededException
import sttp.tapir.RawBodyType
import sttp.tapir.server.netty.NettyServerRequest

import java.nio.charset.StandardCharsets

class NettySyncRequestBodyTest extends AnyFreeSpec with Matchers:

  "publisherToMultipart releases the chunk which exceeds the max length" in {
    val chunk = new DefaultHttpContent(Unpooled.copiedBuffer("x" * 100, StandardCharsets.UTF_8))
    val publisher: Publisher[HttpContent] = (s: Subscriber[? >: HttpContent]) =>
      s.onSubscribe(new Subscription:
        private var sent = false
        override def request(n: Long): Unit =
          if !sent then
            sent = true
            s.onNext(chunk)
        override def cancel(): Unit = ()
      )

    val request = new DefaultStreamedHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/", publisher)
    request.headers().set(HttpHeaderNames.CONTENT_TYPE, "multipart/form-data; boundary=b")
    val body = new NettySyncRequestBody(_ => fail(), _ => (), None, None)

    a[StreamMaxLengthExceededException] should be thrownBy
      body.publisherToMultipart(request, NettyServerRequest(request, null), RawBodyType.MultipartBody(Map.empty, None), Some(10L))
    chunk.refCnt() shouldBe 0
  }
