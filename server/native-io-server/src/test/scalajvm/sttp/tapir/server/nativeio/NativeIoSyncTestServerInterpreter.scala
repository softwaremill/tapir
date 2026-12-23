package sttp.tapir.server.nativeio

import java.util.concurrent.CompletableFuture
import scala.concurrent.duration.FiniteDuration

import cats.effect.{IO, Resource}
import ox.{never, supervised}
import sttp.capabilities.WebSockets
import sttp.shared.Identity
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.tests.TestServerInterpreter
import sttp.tapir.tests.Port

import net.reactivecore.nativeio.http.server.{HttpHandler, HttpServer, HttpServerOptions}

/** Runs tapir's test endpoints on an [[HttpServer]] on a free port of `localhost`. */
class NativeIoSyncTestServerInterpreter
    extends TestServerInterpreter[Identity, OxStreams & WebSockets, NativeIoSyncServerOptions, HttpHandler] {

  override def route(es: List[ServerEndpoint[OxStreams & WebSockets, Identity]], interceptors: Interceptors): HttpHandler =
    NativeIoSyncServerInterpreter(es, interceptors(NativeIoSyncServerOptions.customiseInterceptors).options)

  override def server(route: HttpHandler, gracefulShutdownTimeout: Option[FiniteDuration]): Resource[IO, Port] =
    Resource
      .make(IO.blocking(NativeIoSyncTestServerInterpreter.start(route)))(running => IO.blocking(running.stop()))
      .map(_.port)
}

object NativeIoSyncTestServerInterpreter {

  /** A server running in a scope on a thread of its own. */
  final class Running(val port: Int, server: HttpServer, scope: Thread) {

    /** Stops the server gracefully and ends its scope. */
    def stop(): Unit = {
      server.stop()
      scope.interrupt()
      scope.join()
    }
  }

  /** Starts a server for `handler`. */
  def start(handler: HttpHandler): Running = {
    val started = new CompletableFuture[HttpServer]()
    val scope = Thread.ofVirtual().start { () =>
      try {
        supervised {
          started.complete(HttpServer.start(HttpServerOptions(host = "localhost", port = 0), handler))
          never
        }
      } catch {
        case _: InterruptedException => ()
        case e: Throwable            => started.completeExceptionally(e): Unit
      }
    }
    val server = started.get()
    new Running(server.localAddress.getPort, server, scope)
  }
}
