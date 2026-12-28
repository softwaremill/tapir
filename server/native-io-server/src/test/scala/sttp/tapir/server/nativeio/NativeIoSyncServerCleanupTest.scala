package sttp.tapir.server.nativeio

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import ox.{never, supervised, Chunk}
import ox.flow.Flow
import sttp.tapir.*

import net.reactivecore.nativeio.TcpConnection
import net.reactivecore.nativeio.http.websocket.{WebSocket, WebSocketOptions}

/** Runs on the JVM and on Scala Native. */
class NativeIoSyncServerCleanupTest extends AnyFunSuite with Matchers {

  /** Seconds to wait for a condition. */
  private val Timeout = 10L

  test("deletes the file of a request body when a client disconnect interrupts the response") {
    val created = new AtomicReference[Option[File]](None)
    val streaming = new CountDownLatch(1)
    val upload = endpoint.post
      .in("upload")
      .in(fileBody)
      .out(streamBinaryBody(OxStreams)(CodecFormat.OctetStream()))
      .handleSuccess { _ =>
        Flow.usingEmit[Chunk[Byte]] { _ =>
          streaming.countDown()
          never
        }
      }
    val options = NativeIoSyncServerOptions.default.copy(createFile = _ => {
      val file = Defaults.createTempFile()
      created.set(Some(file))
      file
    })
    supervised {
      val server = NativeIoSyncServer()
        .options(options)
        .host("127.0.0.1")
        .port(0)
        .modifyServerOptions(_.copy(disconnectWatchDelay = 100.millis))
        .addEndpoint(upload)
        .start()
      val connection = TcpConnection.connect("127.0.0.1", server.localAddress.getPort)
      val request = "POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\n\r\nhello".getBytes(StandardCharsets.US_ASCII)
      connection.write(request, 0, request.length)
      streaming.await(Timeout, TimeUnit.SECONDS) shouldBe true
      created.get.exists(_.exists()) shouldBe true
      connection.close()
      eventually(created.get.exists(!_.exists()))
    }
  }

  test("ends a WebSocket whose pipe ignores its input once the client closed") {
    val ended = new CountDownLatch(1)
    val events = endpoint.get
      .in("events")
      .out(webSocketBody[String, CodecFormat.TextPlain, String, CodecFormat.TextPlain](OxStreams))
      .handleSuccess { _ => (_: Flow[String]) =>
        Flow.usingEmit[String] { _ =>
          try never
          finally ended.countDown()
        }
      }
    val options = NativeIoSyncServerOptions.default.copy(webSocket = WebSocketOptions(closeTimeout = 200.millis))
    supervised {
      val server = NativeIoSyncServer().options(options).host("127.0.0.1").port(0).addEndpoint(events).start()
      val socket = WebSocket.connect(TcpConnection.connect("127.0.0.1", server.localAddress.getPort), "localhost", "/events")
      socket.close()
      ended.await(Timeout, TimeUnit.SECONDS) shouldBe true
    }
  }

  /** Waits until `condition` holds, for at most [[Timeout]] seconds. */
  private def eventually(condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Timeout)
    while (!condition) {
      if (System.nanoTime() > deadline) fail("Condition not met in time")
      Thread.sleep(10)
    }
  }
}
