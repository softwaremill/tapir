package sttp.tapir.server.nativeio

import cats.effect.unsafe.implicits.global
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AsyncFunSuite
import ox.flow.Flow
import sttp.capabilities.WebSockets
import sttp.monad.{IdentityMonad, MonadError}
import sttp.shared.Identity
import sttp.tapir.server.tests.*
import sttp.tapir.tests.Test

import net.reactivecore.nativeio.http.server.HttpHandler

class NativeIoSyncServerTest extends AsyncFunSuite with BeforeAndAfterAll {
  private given MonadError[Identity] = IdentityMonad

  private val (backend, stopBackend) = backendResource.allocated.unsafeRunSync()

  /** The test that expects the reason `normal closure` in the answer to a client's close frame. */
  private val EchoesCloseReason = "string client-terminated echo"

  {
    val interpreter = new NativeIoSyncTestServerInterpreter()
    val createServerTest = new DefaultCreateServerTest(backend, interpreter)
    val tests =
      new AllServerTests(createServerTest, interpreter, backend, multipart = true).tests() ++
        new ServerStreamingTests(createServerTest).tests(OxStreams)(_.runDrain()) ++
        webSocketTests(createServerTest)
    tests.foreach(t => test(t.name)(t.f()))
  }

  private def webSocketTests(
      createServerTest: DefaultCreateServerTest[Identity, OxStreams & WebSockets, NativeIoSyncServerOptions, HttpHandler]
  ): List[Test] = {
    val tests = new ServerWebSocketTests(createServerTest, OxStreams, autoPing = true, handlePong = true) {
      def functionToPipe[A, B](f: A => B): streams.Pipe[A, B] = _.map(f)
      def emptyPipe[A, B]: streams.Pipe[A, B] = _ => Flow.empty
    }
    (tests.tests() ++ tests.unsupportedVersionTests()).filterNot(_.name.endsWith(EchoesCloseReason))
  }

  override protected def afterAll(): Unit = {
    stopBackend.unsafeRunSync()
    super.afterAll()
  }
}
