# Running as a Netty-based server

To expose an endpoint using a [Netty](https://netty.io)-based server, first add the following dependency:

```scala
// if you want to use Java 21+ Virtual Threads & direct-style:
"com.softwaremill.sttp.tapir" %% "tapir-netty-server-sync" % "@VERSION@"

// if you are using Future:
"com.softwaremill.sttp.tapir" %% "tapir-netty-server" % "@VERSION@"

// if you are using cats-effect:
"com.softwaremill.sttp.tapir" %% "tapir-netty-server-cats" % "@VERSION@"

// if you are using zio:
"com.softwaremill.sttp.tapir" %% "tapir-netty-server-zio" % "@VERSION@"
```

Then, use:

- `NettySyncServer().addEndpoints` to expose direct-style server endpoints
  (using Virtual Threads). Streaming & WebSockets are supported with Ox Flows.
- `NettyFutureServer().addEndpoints` to expose `Future`-based server endpoints.
- `NettyCatsServer().addEndpoints` to expose `F`-based server endpoints, where
  `F` is any cats-effect supported effect. Streaming & WebSockets are supported
  with fs2.
- `NettyZioServer().addEndpoints` to expose `ZIO`-based server endpoints, where
  `R` represents ZIO requirements supported effect. Streaming & WebSockets are
  supported with ZIO Streams.

These methods require a single, or a list of `ServerEndpoint`s, which can be
created by adding [server logic](logic.md) to an endpoint.

For example, using direct style:

```scala mdoc:compile-only
import sttp.tapir.*
import sttp.tapir.server.netty.sync.NettySyncServer

val helloWorld = endpoint
  .get
  .in("hello").in(query[String]("name"))
  .out(stringBody)
  .handleSuccess(name => s"Hello, $name!")

NettySyncServer().addEndpoint(helloWorld).startAndWait()
```

## Direct-style

The `tapir-netty-server-sync` provides a direct-style server using Netty behind
the scenes. The implementation uses `Identity[T]` as the "effect" type.
`Identity[A]` simplifies to  just `A`, representing direct style. The module is
available only for Scala 3.

See [examples](../examples.md) labeled with `Direct`.

To provide server logic for an endpoint when using the `-sync` server, you can
use the dedicated `handle...` methods, and its variants. This provides better
type inference.

To learn more about handling concurrency and streaming with Ox and `Flow`s, see
its [documentation](https://ox.softwaremill.com/).

### Stopping the server

A server started using `start()` runs until the scope in which it was started
ends, or until `stop()` is called on the returned binding. In both cases, it's
stopped gracefully (see [graceful shutdown](#graceful-shutdown)). Calling
`stop()` is needed only to stop the server before its scope ends, e.g. when that
scope lasts for the whole application. Alternatively, start the server in a
nested scope, which ends when the server should stop.

If server logic fails with a `VirtualMachineError` other than a
`StackOverflowError`, such as an `OutOfMemoryError`, the request gets a 500,
then the server is stopped, and its scope fails with that error. Any other
error, including `StackOverflowError` and `LinkageError`, only fails the
request with a 500.

## Graceful shutdown

When a server is stopped, e.g. using the binding's `stop()` method, it:

* stops accepting new connections, and closes idle ones right away
* lets in-flight requests complete, closing each connection once its last
  response is sent. New requests get a 503, or are dropped if they follow other
  requests on the same connection which are still running
* sends web sockets a close frame with status 1001 (Going Away). Frames which
  the server logic sends after it are dropped. Once the client answers the
  close frame, the connection is closed, and the web socket's pipe is
  stopped
* once all connections are closed, or the graceful shutdown timeout passes (see
  [below](#server-socket-configuration)), closes the remaining connections, and
  releases the server's resources

As new connections are refused right away, behind a load balancer, first take
the instance out of rotation (e.g. fail the readiness check) and wait until the
load balancer stops sending new connections, then stop the server.

## Configuration

The interpreters can be configured by providing an
`Netty[Sync|Future|...]ServerOptions` value, see [server options](options.md)
for details.

Some options can be configured directly using a `Netty[Sync|Future|...]Server`
instance, such as the host and port. Others can be passed using the
`Netty[Sync|Future|...]Server (options)` methods. Options may also be overridden
when adding endpoints. For example:

```scala mdoc:compile-only
import sttp.tapir.server.netty.NettyConfig
import sttp.tapir.server.netty.sync.{NettySyncServer, NettySyncServerOptions}

// customising the port
NettySyncServer().port(9090).addEndpoints(???)

// customising the interceptors
NettySyncServer(NettySyncServerOptions.customiseInterceptors.serverLog(None).options)

// customise Netty config
NettySyncServer(NettyConfig.default.socketBacklog(256))
```

```{note}
Unlike other server interpreters, the Netty-based servers are by default
configured to return a 404, in case none of the given endpoints match a request.
This can be changed by using a different `RejectHandler`.

This is due to the fact that usually no other routes (other than generated from
Tapir's endpoints) are added to a Netty server.
```

### Server socket configuration

`NettyConfig` exposes a number of configuration options which allows to
customise the server socket, such as:
* request timeout, see [request timeout](#request-timeout) below
* connection timeout
* linger timeout
* graceful shutdown timeout: how long a stopped server waits for in-flight
  requests and web sockets to finish, 10 seconds by default; see
  [graceful shutdown](#graceful-shutdown)
* server header
* maximum number of connections
* custom netty pipeline & low-level logging handlers; a custom pipeline should
  use `TapirHttpStreamsServerHandler` instead of `HttpStreamsServerHandler`, as
  otherwise `Expect: 100-continue` requests with streamed bodies might hang;
  tapir's handler must be added without an executor group

For example, to change the request timeout:

```scala mdoc:compile-only
import sttp.tapir.server.netty.NettyConfig
import scala.concurrent.duration.*

val config = NettyConfig.default.requestTimeout(5.seconds)
```

### Request timeout

Spans from receiving the request headers to starting to write a response, so it
also bounds how long the client has to send the body: keep it higher than your
longest upload, and lower than `idleTimeout`. When exceeded, an empty response
with `Connection: close` is sent and the connection is closed - `503` if the
request had been received in full or the client awaits `100 Continue`, `408` if
the client stalled sending the body. If a response to an earlier request on the
connection is still being sent, the connection is only closed.
Ignored for Web Sockets, once the handshake has been established.

## Web sockets

### tapir-netty-server-sync

In the Loom-based backend, Tapir uses [Ox](https://ox.softwaremill.com) to
manage concurrency, and your transformation pipeline should be represented as
`Flow[A] => Flow[B]`. Any forks started within this function will be run under a
safely isolated internal scope. See
[examples/websocket/WebSocketNettySyncServer.scala](https://github.com/softwaremill/tapir/blob/master/examples/src/main/scala/sttp/tapir/examples/websocket/WebSocketNettySyncServer.scala)
for a full example.

```{note}
The pipeline transforms a source of incoming web socket messages (received from
the client), into a source of outgoing web socket messages (which will be sent
to the client), within some concurrency scope. Once the incoming source is done,
the client has closed the connection. In that case, remember to close the
outgoing source as well: otherwise the scope will leak and won't be closed. An
error will be logged if the outgoing channel is not closed within a timeout
after a close frame is received.
```

### tapir-netty-server-cats

The Cats Effects interpreter supports web sockets, with pipes of type
`fs2.Pipe[F, REQ, RESP]`. See [web sockets](../endpoint/websockets.md) for more
details.

To create a web socket endpoint, use Tapir's `out(webSocketBody)` output type:

```scala mdoc:compile-only
import cats.effect.kernel.Resource
import cats.effect.{IO, ResourceApp}
import cats.syntax.all.*
import fs2.Pipe
import sttp.capabilities.fs2.Fs2Streams
import sttp.tapir.*
import sttp.tapir.server.netty.cats.NettyCatsServer
import sttp.ws.WebSocketFrame

import scala.concurrent.duration.*

object WebSocketsNettyCatsServer extends ResourceApp.Forever {

  // Web socket endpoint
  val wsEndpoint =
    endpoint.get
      .in("ws")
      .out(
        webSocketBody[String, CodecFormat.TextPlain, String, CodecFormat.TextPlain](Fs2Streams[IO])
          .concatenateFragmentedFrames(false) // All these options are supported by tapir-netty
          .ignorePong(true)
          .autoPongOnPing(true)
          .decodeCloseRequests(false)
          .decodeCloseResponses(false)
          .autoPing(Some((10.seconds, WebSocketFrame.Ping("ping-content".getBytes))))
      )

  // Your processor transforming a stream of requests into a stream of responses
  val pipe: Pipe[IO, String, String] = requestStream => requestStream.evalMap(str => IO.pure(str.toUpperCase))
  // Alternatively, requests can be ignored and the backend can be turned into a stream emitting frames to the client:
  // val pipe: Pipe[IO, String, String] = requestStream => someDataEmittingStream.concurrently(requestStream.as(()))

  val wsServerEndpoint = wsEndpoint.serverLogicSuccess(_ => IO.pure(pipe))

  // A regular /GET endpoint
  val helloWorldEndpoint: PublicEndpoint[String, Unit, String, Any] =
    endpoint.get.in("hello").in(query[String]("name")).out(stringBody)

  val helloWorldServerEndpoint = helloWorldEndpoint
    .serverLogicSuccess(name => IO.pure(s"Hello, $name!"))

  override def run(args: List[String]) = NettyCatsServer
    .io()
    .flatMap { server =>
      Resource
        .make(
          server
            .port(8080)
            .host("localhost")
            .addEndpoints(List(wsServerEndpoint, helloWorldServerEndpoint))
            .start()
        )(_.stop())
        .as(())
    }
}
```

## Response compression

The Netty server supports automatic HTTP response compression using gzip or
deflate encoding. When enabled, the server will:
- Inspect the client's `Accept-Encoding` header
- Compress responses when the client supports gzip or deflate
- Add the appropriate `Content-Encoding` header to compressed responses

Compression is disabled by default. To enable it:

```scala mdoc:compile-only
import sttp.tapir.server.netty.{NettyConfig, NettyCompressionConfig, NettyFutureServer}
import scala.concurrent.ExecutionContext.Implicits.global

// Enable compression with Netty's default settings
val config1 = NettyConfig.default.withCompressionEnabled

// Or use the compression config explicitly
val config2 = NettyConfig.default.compressionConfig(NettyCompressionConfig.enabled)

// Start server with compression enabled
NettyFutureServer(config1).addEndpoints(???)
```

### When to use compression

Compression is most beneficial for:
- Large text responses (JSON, XML, HTML, etc.)
- Responses over slow networks
- APIs with high bandwidth usage

The compression is applied automatically by Netty based on the client's
`Accept-Encoding` header. All responses that match the client's accepted
encodings will be compressed using Netty's default compression settings.

## Server Sent Events

### tapir-netty-server-sync

The interpreter supports [SSE (Server Sent Events)](https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events/Using_server-sent_events). 

For example, to define an endpoint that returns event stream:

```scala mdoc:compile-only
import ox.flow.Flow
import sttp.model.sse.ServerSentEvent
import sttp.tapir.*
import sttp.tapir.server.netty.sync.serverSentEventsBody

import scala.concurrent.duration.*

val sseEndpoint = endpoint.get.out(serverSentEventsBody)

val sseFlow = Flow
  .tick(1.second) // emit a new event every second
  .take(10)
  .map(_ => s"Event at ${System.currentTimeMillis()}")
  .map(event => ServerSentEvent(data = Some(event)))

val sseServerEndpoint = sseEndpoint.handleSuccess(_ => sseFlow)
```

## Domain socket support

There is possibility to use Domain socket instead of TCP for handling traffic.

```scala mdoc:compile-only
import sttp.tapir.*
import sttp.tapir.server.netty.{NettyFutureServer, NettyFutureDomainSocketBinding}

import java.nio.file.Paths
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

import io.netty.channel.unix.DomainSocketAddress

val serverBinding: Future[NettyFutureDomainSocketBinding] =
  NettyFutureServer().addEndpoint(
    endpoint.get.in("hello").in(query[String]("name")).out(stringBody).serverLogic(name =>
      Future.successful[Either[Unit, String]](Right(s"Hello, $name!")))
  )
  .startUsingDomainSocket(Paths.get(System.getProperty("java.io.tmpdir"), "hello"))
```

## Logging

By default, [logging](debugging.md) of handled requests and exceptions is enabled, and uses an slf4j logger.
