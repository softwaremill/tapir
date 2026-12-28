# Running as a native-io server

```{note}
The native-io server runs on the JVM (JDK 21 or newer, as it uses virtual threads) and on Scala Native. It requires
Scala 3.
```

[native-io](https://github.com/reactivecore/native-io) is a direct-style networking library for the JVM and Scala Native,
built on [Ox](https://ox.softwaremill.com). Its HTTP/1.1 server runs each request on its own virtual thread, so the
server logic of endpoints is written in direct style, without effect wrappers. To expose endpoints with it, add the
following dependency (use `%%%` with Scala Native):

```scala
"com.softwaremill.sttp.tapir" %% "tapir-native-io-server" % "@VERSION@"
```

Endpoints are interpreted as `ServerEndpoint[OxStreams & WebSockets, Identity]`, where `Identity[T]` means just `T`.
Start a server and block the current thread until it is interrupted:

```scala mdoc:compile-only
import sttp.tapir.*
import sttp.tapir.server.nativeio.NativeIoSyncServer

val helloEndpoint = endpoint.get
  .in("hello")
  .in(query[String]("name"))
  .out(stringBody)
  .handleSuccess(name => s"Hello, $name!")

NativeIoSyncServer().port(8080).addEndpoint(helloEndpoint).startAndWait()
```

When interrupted, `startAndWait()` stops the server gracefully: it accepts no further connections and lets running
requests finish within the shutdown timeout.

To run the server within an Ox scope instead, use `start()`. It returns the running server, which stops when the scope
ends, or gracefully with `stop()`:

```scala mdoc:compile-only
import ox.*
import sttp.tapir.*
import sttp.tapir.server.nativeio.NativeIoSyncServer

val helloEndpoint = endpoint.get.in("hello").out(stringBody).handleSuccess(_ => "Hello!")

supervised {
  val server = NativeIoSyncServer().port(0).addEndpoint(helloEndpoint).start()
  println(s"Listening on ${server.localAddress}")
  // ...
  server.stop()
}
```

## Configuration

The interceptors (logging, error handling, metrics, CORS, ...) are configured through `NativeIoSyncServerOptions`, as
described in [server options](options.md). The address, connection limits and timeouts of the HTTP server are set with
`modifyServerOptions`:

```scala mdoc:compile-only
import scala.concurrent.duration.*
import sttp.tapir.server.interceptor.cors.CORSInterceptor
import sttp.tapir.server.nativeio.{NativeIoSyncServer, NativeIoSyncServerOptions}

val options = NativeIoSyncServerOptions.customiseInterceptors
  .corsInterceptor(CORSInterceptor.default)
  .options

NativeIoSyncServer()
  .options(options)
  .host("127.0.0.1")
  .port(8080)
  .modifyServerOptions(_.copy(maxConnections = 1000, idleTimeout = 30.seconds, shutdownTimeout = 5.seconds))
  .startAndWait()
```

The default server log prints exceptions of the server logic to stderr, and nothing else.

To use the interpreter with an own native-io `HttpServer`, `NativeIoSyncServerInterpreter(endpoints, options)` returns
its `HttpHandler`.

## Streaming and Server Sent Events

Streaming bodies are Ox flows of byte chunks, described by the `OxStreams` capability of
`sttp.tapir.server.nativeio`. A flow in a response is sent to the client as its chunks are emitted. For Server Sent
Events, use `serverSentEventsBody`:

```scala mdoc:compile-only
import scala.concurrent.duration.*
import ox.flow.Flow
import sttp.model.sse.ServerSentEvent
import sttp.tapir.*
import sttp.tapir.server.nativeio.serverSentEventsBody

val sseEndpoint = endpoint.get
  .in("ticks")
  .out(serverSentEventsBody)
  .handleSuccess(_ => Flow.tick(1.second).take(5).map(_ => ServerSentEvent(Some("tick"))))
```

## Web sockets

A web socket endpoint is handled by a pipe, `Flow[REQ] => Flow[RESP]`. The pipe's input is read as the pipe consumes
it; the web socket closes when the pipe's output completes:

```scala mdoc:compile-only
import sttp.capabilities.WebSockets
import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.nativeio.{NativeIoSyncServer, OxStreams}

val wsEndpoint: ServerEndpoint[OxStreams & WebSockets, Identity] = endpoint.get
  .in("echo")
  .out(webSocketBody[String, CodecFormat.TextPlain, String, CodecFormat.TextPlain](OxStreams))
  .handleSuccess(_ => requests => requests.map(text => s"echo: $text"))

NativeIoSyncServer().port(8080).addEndpoint(wsEndpoint).startAndWait()
```

The limits and timeouts of web sockets are set with the `webSocket` field of `NativeIoSyncServerOptions`.
