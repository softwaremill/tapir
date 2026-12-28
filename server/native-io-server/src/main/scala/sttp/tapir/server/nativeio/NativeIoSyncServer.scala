package sttp.tapir.server.nativeio

import java.util.concurrent.{CompletableFuture, ExecutionException}
import java.util.concurrent.atomic.AtomicReference

import ox.{Ox, never, supervised}
import sttp.capabilities.WebSockets
import sttp.shared.Identity
import sttp.tapir.server.ServerEndpoint

import net.reactivecore.nativeio.http.server.{HttpServer, HttpServerOptions}

/** A server for tapir endpoints whose logic runs in direct style, each request on its own virtual thread.
  *
  * @param endpoints
  *   the endpoints, tried in order
  * @param options
  *   tapir's interceptors
  * @param serverOptions
  *   address, limits and timeouts of the HTTP server
  */
final case class NativeIoSyncServer(
    endpoints: Vector[ServerEndpoint[OxStreams & WebSockets, Identity]] = Vector.empty,
    options: NativeIoSyncServerOptions = NativeIoSyncServerOptions.default,
    serverOptions: HttpServerOptions = HttpServerOptions()
) {

  /** Returns this server with `endpoint` added after the others. */
  def addEndpoint(endpoint: ServerEndpoint[OxStreams & WebSockets, Identity]): NativeIoSyncServer = {
    addEndpoints(List(endpoint))
  }

  /** Returns this server with `endpoints` added after the others. */
  def addEndpoints(endpoints: List[ServerEndpoint[OxStreams & WebSockets, Identity]]): NativeIoSyncServer = {
    copy(endpoints = this.endpoints ++ endpoints)
  }

  /** Returns this server with other interceptors. */
  def options(options: NativeIoSyncServerOptions): NativeIoSyncServer = copy(options = options)

  /** Returns this server with the options of its HTTP server changed by `change`. */
  def modifyServerOptions(change: HttpServerOptions => HttpServerOptions): NativeIoSyncServer = {
    copy(serverOptions = change(serverOptions))
  }

  /** Returns this server listening on `host`, a host name or IP address. */
  def host(host: String): NativeIoSyncServer = modifyServerOptions(_.copy(host = host))

  /** Returns this server listening on `port`; `0` picks a free one. */
  def port(port: Int): NativeIoSyncServer = modifyServerOptions(_.copy(port = port))

  /** Starts the server in the current scope; it stops at once when the scope ends.
    *
    * @return
    *   the running server, with its address and a graceful `stop()`
    * @throws java.net.BindException
    *   when the address is in use
    * @throws java.net.UnknownHostException
    *   when the host does not resolve
    */
  def start()(using Ox): HttpServer =
    HttpServer.start(serverOptions, NativeIoSyncServerInterpreter(endpoints.toList, options))

  /** Starts the server and blocks until the thread is interrupted; then stops it gracefully.
    *
    * @throws java.net.BindException
    *   when the address is in use
    * @throws java.net.UnknownHostException
    *   when the host does not resolve
    * @throws InterruptedException
    *   once the server has stopped
    */
  def startAndWait(): Unit = {
    val started = new CompletableFuture[HttpServer]()
    val failure = new AtomicReference[Option[Throwable]](None)
    val scope = new Thread(() => runInScope(started, failure), "native-io-server-scope")
    scope.start()
    try {
      val server =
        try {
          started.get()
        } catch {
          case e: ExecutionException => throw e.getCause
        }
      try {
        scope.join()
      } finally {
        server.stop()
      }
    } finally {
      scope.interrupt()
      scope.join()
    }
    failure.get.foreach(e => throw e)
  }

  /** Runs the server in a scope of its own until interrupted; reports it in `started`, a later failure in `failure`. */
  private def runInScope(started: CompletableFuture[HttpServer], failure: AtomicReference[Option[Throwable]]): Unit = {
    try {
      supervised {
        started.complete(start())
        never
      }
    } catch {
      case _: InterruptedException        => ()
      case e: Throwable if started.isDone => failure.set(Some(e))
      case e: Throwable                   => started.completeExceptionally(e): Unit
    }
  }
}
