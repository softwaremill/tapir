package sttp.tapir.server.nativeio

import java.net.BindException
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.util.{Try, Using}

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import ox.{fork, forkCancellable, supervised}
import sttp.client4.*
import sttp.model.StatusCode
import sttp.tapir.*

import net.reactivecore.nativeio.{TcpConnection, TcpListener}
import net.reactivecore.nativeio.sttpclient.NativeIoSyncBackend

/** Runs on the JVM and on Scala Native. */
class NativeIoSyncServerSmokeTest extends AnyFunSuite with Matchers {

  private val hello = endpoint.get
    .in("hello")
    .in(query[String]("name"))
    .out(stringBody)
    .handleSuccess(name => s"Hello, $name!")

  private val echo = endpoint.post
    .in("echo")
    .in(stringBody)
    .out(stringBody)
    .handleSuccess(identity)

  test("serves endpoints and answers unknown paths with 404") {
    withBackend { backend =>
      supervised {
        val server = NativeIoSyncServer().host("localhost").port(0).addEndpoints(List(hello, echo)).start()
        val base = uri"http://localhost:${server.localAddress.getPort}"

        val greeting = basicRequest.get(base.addPath("hello").addParam("name", "native")).send(backend)
        greeting.code shouldBe StatusCode.Ok
        greeting.body shouldBe Right("Hello, native!")

        basicRequest.post(base.addPath("echo")).body("ping").send(backend).body shouldBe Right("ping")
        basicRequest.get(base.addPath("missing")).send(backend).code shouldBe StatusCode.NotFound
      }
    }
  }

  test("startAndWait throws when the server cannot start") {
    Using.resource(TcpListener.bind("127.0.0.1", 0)) { listener =>
      val server = NativeIoSyncServer().host("127.0.0.1").port(listener.localAddress.getPort)
      a[BindException] should be thrownBy server.startAndWait()
    }
  }

  test("startAndWait serves until interrupted, then lets running requests finish") {
    val started = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val slow = endpoint.get.in("slow").out(stringBody).handleSuccess { _ =>
      started.countDown()
      release.await()
      "done"
    }
    val port = Using.resource(TcpListener.bind("127.0.0.1", 0))(_.localAddress.getPort)
    val base = uri"http://127.0.0.1:$port"
    withBackend { backend =>
      supervised {
        val running = forkCancellable {
          NativeIoSyncServer().host("127.0.0.1").port(port).addEndpoints(List(echo, slow)).startAndWait()
        }
        eventually(accepts(port))
        val client = fork(basicRequest.get(base.addPath("slow")).send(backend))
        started.await(Timeout, TimeUnit.SECONDS) shouldBe true
        running.cancelNow()
        eventually(!accepts(port))
        release.countDown()
        val reply = client.join()
        (reply.code, reply.body) shouldBe ((StatusCode.Ok, Right("done")))
      }
    }
  }

  /** Seconds to wait for a condition. */
  private val Timeout = 10L

  /** Whether a connection to `port` of `127.0.0.1` succeeds. */
  private def accepts(port: Int): Boolean = Try(TcpConnection.connect("127.0.0.1", port).close()).isSuccess

  private def withBackend[A](f: SyncBackend => A): A = {
    val backend = NativeIoSyncBackend()
    try f(backend)
    finally backend.close()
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
