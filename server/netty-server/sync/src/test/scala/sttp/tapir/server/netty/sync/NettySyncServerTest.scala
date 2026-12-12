package sttp.tapir.server.netty.sync

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.netty.channel.nio.NioEventLoopGroup
import org.scalactic.source.Position
import org.scalatest.BeforeAndAfterAll
import org.scalatest.compatible.Assertion
import org.scalatest.funsuite.AsyncFunSuite
import org.scalatest.matchers.should.Matchers.*
import org.slf4j.LoggerFactory
import ox.*
import sttp.capabilities.WebSockets
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.*
import sttp.model.*
import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.model.ServerResponse
import sttp.tapir.server.tests.*
import sttp.tapir.tests.*

import scala.concurrent.{Future, Promise}
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import ox.flow.Flow
import scala.annotation.nowarn
import sttp.tapir.server.netty.{NettyConfig, NettyServerStopTests, NettySyncRequestTimeoutTests}
import sttp.model.sse.ServerSentEvent
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.{CancellationException, CompletableFuture, CountDownLatch, TimeUnit}
import scala.util.{Failure, Random, Success, Try}
import sttp.tapir.server.netty.OxServerSentEvents.parseBytesToSSE
import sttp.tapir.server.netty.sync.internal.RequestsNotStarted

class NettySyncServerTest extends AsyncFunSuite with BeforeAndAfterAll {

  val (backend, stopBackend) = backendResource.allocated.unsafeRunSync()
  def testNameFilter: Option[String] = None // define to run a single test (temporarily for debugging)
  {
    @scala.annotation.nowarn
    val eventLoopGroup = new NioEventLoopGroup()

    val interpreter = new NettySyncTestServerInterpreter(eventLoopGroup)
    val createServerTest = new NettySyncCreateServerTest(backend, interpreter)
    // with interruption (the default), request processing is cancelled before a truncated body could be decoded
    val nonInterruptingCreateServerTest = new NettySyncCreateServerTest(
      backend,
      new NettySyncTestServerInterpreter(eventLoopGroup, interruptServerLogicWhenRequestCancelled = false)
    )

    val webSocketTests = new ServerWebSocketTests(createServerTest, OxStreams, autoPing = true, handlePong = true) {
      override def functionToPipe[A, B](f: A => B): OxStreams.Pipe[A, B] = _.map(f)
      override def emptyPipe[A, B]: OxStreams.Pipe[A, B] = _ => Flow.empty
    }

    val tests =
      new AllServerTests(createServerTest, interpreter, backend, staticContent = false, multipart = false)
        .tests() ++
        new ServerGracefulShutdownTests(createServerTest).tests() ++
        new ServerStreamingTests(createServerTest).tests(OxStreams)(_.runDrain()) ++
        webSocketTests.tests() ++
        webSocketTests.gracefulShutdownTests(_ => Flow.tick(100.millis, "tick")) ++
        webSocketTests.unsupportedVersionTests() ++
        new ServerMultipartTests(createServerTest, partOtherHeaderSupport = false).tests() ++
        new ServerIncompleteRequestBodyTests(nonInterruptingCreateServerTest).tests() ++
        NettySyncRequestTimeoutTests(eventLoopGroup, backend).tests() ++
        additionalTests(createServerTest) ++
        expectContinueTests(createServerTest, eventLoopGroup) ++
        List(scopeEndTest(eventLoopGroup)) ++
        List(true, false).flatMap(fatalErrorTests(eventLoopGroup, _)) ++
        new NettyServerStopTests(eventLoopGroup) {
          override def withServer[A](config: NettyConfig)(use: IO[Unit] => IO[A]): IO[A] =
            IO.blocking(supervised {
              val binding = NettySyncServer(config).start()
              use(IO.blocking(binding.stop())).unsafeRunSync()
            })
        }.tests() ++
        List(
          startFailureTest(eventLoopGroup),
          requestsNotStartedTest,
          cancelledBeforeStartTest
        ) ++
        forkLocalTests(eventLoopGroup)

    tests.foreach { t =>
      if (testNameFilter.forall(filter => t.name.contains(filter))) {
        @nowarn implicit val pos: Position = t.pos // used by test macro

        this.test(t.name)(t.f())
      }
    }
  }

  override protected def afterAll(): Unit = {
    stopBackend.unsafeRunSync()
    super.afterAll()
  }

  def additionalTests(createServerTest: CreateServerTest[Identity, OxStreams & WebSockets, NettySyncServerOptions, IdRoute]): List[Test] =
    List(
      {
        def randomUUID = Some(UUID.randomUUID().toString)
        val sse1 = ServerSentEvent(randomUUID, randomUUID, randomUUID, Some(Random.nextInt(200)))
        val sse2 = ServerSentEvent(randomUUID, randomUUID, randomUUID, Some(Random.nextInt(200)))
        createServerTest.testServerLogic(
          endpoint.get.in("sse").out(serverSentEventsBody).handleSuccess(_ => Flow.fromIterable(List(sse1, sse2)))
        ) { (backend, baseUri) =>
          basicRequest
            .get(uri"$baseUri/sse")
            .response(asByteArrayAlways)
            .send(backend)
            .map(_.body)
            .map { bytes =>
              parseBytesToSSE(Flow.fromValues(Chunk.fromArray(bytes))).runToList() shouldBe List(sse1, sse2)
            }
        }
      },
      createServerTest.testServerLogic(
        endpoint.get.in("hello").out(stringBody).handleSuccess(_ => "ok"),
        testNameSuffix = "properly log invalid requests when the URL is malformed"
      ) { (_, baseUri) =>
        IO.blocking {
          @scala.annotation.nowarn
          val conn = new java.net.URL(s"$baseUri/hello?param=%%2G").openConnection().asInstanceOf[java.net.HttpURLConnection]
          try conn.getResponseCode() shouldBe 400
          finally conn.disconnect
        }
      },
      // the only way for a request to fail, instead of resulting in a 500 response created by the exception interceptor; only errors such
      // as an OutOfMemoryError stop the server (see fatalErrorTests)
      createServerTest.testServerLogic(
        endpoint.get
          .in(query[Boolean]("fail"))
          .out(stringBody)
          .handleSuccess(fail => if fail then throw new LinkageError("boom") else "ok"),
        "respond with 500 to a request failing with a fatal error, and handle later requests on the same connection"
      ) { (_, baseUri) =>
        rawSocket(baseUri.port.get).use { socket =>
          for {
            _ <- sendRaw(socket, rawGet("/?fail=true"))
            response1 <- readRawResponse(socket)
            _ <- sendRaw(socket, rawGet("/?fail=false"))
            response2 <- readRawResponse(socket)
          } yield List(response1, response2) shouldBe List((500, ""), (200, "ok"))
        }
      },
      // #5150: large InputStream responses previously caused StackOverflowError due to recursive readNextChunkIfNeeded
      createServerTest.testServerLogic(
        endpoint.get
          .in("large-stream")
          .out(inputStreamBody)
          .handleSuccess(_ => new java.io.ByteArrayInputStream(new Array[Byte](10 * 1024 * 1024))),
        testNameSuffix = "large InputStream response should not cause StackOverflowError"
      ) { (backend, baseUri) =>
        basicRequest
          .get(uri"$baseUri/large-stream")
          .response(asByteArrayAlways)
          .send(backend)
          .map(_.body.length shouldBe 10 * 1024 * 1024)
      }, {
        // the sync version of ServerCancellationTests, which needs a cats Async instance
        val started = new CountDownLatch(1)
        val interrupted = new CountDownLatch(1)
        createServerTest.testServerLogic(
          endpoint.get
            .out(stringBody)
            .handleSuccess { _ =>
              started.countDown()
              try
                Thread.sleep(15000)
                "done"
              catch
                case e: InterruptedException =>
                  interrupted.countDown()
                  throw e
            },
          "client disconnecting interrupts the server logic"
        ) { (_, baseUri) =>
          for {
            startedBeforeDisconnect <- rawSocket(baseUri.port.get).use { socket =>
              sendRaw(socket, rawGet()) >> IO.blocking(started.await(10, TimeUnit.SECONDS))
            }
            wasInterrupted <- IO.blocking(interrupted.await(10, TimeUnit.SECONDS))
          } yield (startedBeforeDisconnect, wasInterrupted) shouldBe ((true, true))
        }
      }
    )

  /** Sync-only: when the scope in which the server is started ends, in-flight requests should complete before they are interrupted. */
  def scopeEndTest(eventLoopGroup: NioEventLoopGroup): Test =
    Test("Server completes in-flight requests when the enclosing scope ends") {
      val requestReceived = new CountDownLatch(1)
      val slow = endpoint.get.in("slow").out(stringBody).handleSuccess { _ =>
        requestReceived.countDown()
        Thread.sleep(2000)
        "done"
      }
      val config = NettyConfig.default
        .eventLoopGroup(eventLoopGroup)
        .randomPort
        .withDontShutdownEventLoopGroupOnClose
        .withGracefulShutdownTimeout(10.seconds)
      // fails instead of hanging, if the scope doesn't end
      val (requestArrived, response) = timeout(20.seconds)(abandonOnInterrupt(supervised {
        val binding = NettySyncServer(config).addEndpoint(slow).start()
        val response = basicRequest.get(uri"http://localhost:${binding.port}/slow").send(backend).unsafeToFuture()
        val requestArrived = requestReceived.await(10, TimeUnit.SECONDS)
        (requestArrived, response) // the scope ends while the request is in flight
      }))
      assert(requestArrived)
      response.map(_.body shouldBe Right("done"))
    }

  /** Sync-only: the server is started in a fork, from which a start failure is passed to the caller. */
  def startFailureTest(eventLoopGroup: NioEventLoopGroup): Test =
    Test("start() throws the error, if the server can't be started") {
      // the same address as the server's, as e.g. macOS allows binding to it, if the port is taken on the wildcard address
      val taken = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("localhost"))
      try
        val config = NettyConfig.default.eventLoopGroup(eventLoopGroup).port(taken.getLocalPort).withDontShutdownEventLoopGroupOnClose
        // fails instead of hanging, if start() doesn't return
        val result = Try(timeout(10.seconds)(abandonOnInterrupt(supervised(NettySyncServer(config).start().port))))
        result.failed.get shouldBe a[java.io.IOException] // not wrapped
      finally taken.close()
    }

  /** Sync-only: server logic runs in forks which are nested in the scope in which the server is started. */
  def forkLocalTests(eventLoopGroup: NioEventLoopGroup): List[Test] = List(true, false).map { interrupt =>
    Test(s"server logic sees the fork local values of the scope in which the server is started (interruption: $interrupt)") {
      val local = ForkLocal("default")
      val options = NettySyncServerOptions.default.copy(interruptServerLogicWhenRequestCancelled = interrupt)
      val config = NettyConfig.default.eventLoopGroup(eventLoopGroup).randomPort.withDontShutdownEventLoopGroupOnClose
      val readLocal = endpoint.get.out(stringBody).handleSuccess(_ => local.get())
      // fails instead of hanging
      val response = timeout(20.seconds)(abandonOnInterrupt(local.supervisedWhere("set") {
        val binding = NettySyncServer(options, config).addEndpoint(readLocal).start()
        basicRequest.get(uri"http://localhost:${binding.port}").send(backend).unsafeRunSync()
      }))
      response.body shouldBe Right("set")
    }
  }

  /** A request queued to the server's scope just before it fails is never run; that's not reproducible deterministically, hence only the
    * bookkeeping is tested.
    */
  def requestsNotStartedTest: Test =
    Test("requests which haven't started when the server's scope fails are failed") {
      val requests = new RequestsNotStarted
      val (started, notStarted, addedAfterFailure) = (Promise[Unit](), Promise[Unit](), Promise[Unit]())
      requests.add(started)
      requests.add(notStarted)
      requests.remove(started)
      requests.scopeFailed()
      requests.add(addedAfterFailure)
      List(started, notStarted, addedAfterFailure).map(_.isCompleted) shouldBe List(false, true, true)
    }

  /** Otherwise, the request isn't released, as that's done once the response completes. Not reachable reliably with a real client. */
  def cancelledBeforeStartTest: Test =
    Test("the response to a request cancelled before its server logic starts is completed") {
      supervised {
        val runner = inScopeRunner()
        val unblockRunner = new CountDownLatch(1)
        // the runner runs functions one at a time, so the server logic can't start until this one ends
        runner.async(unblockRunner.await())
        try
          val (response, cancel) = NettySyncServer().unsafeRunF(runner, new RequestsNotStarted)(() => ServerResponse.notFound)
          cancel().discard
          response.value should matchPattern { case Some(Failure(_: CancellationException)) => }
        finally unblockRunner.countDown()
      }
    }

  /** Sync-only: whether or not server logic is interrupted when a request is cancelled, an error after which the JVM is in an unknown state
    * fails the server's scope; other errors only fail the request.
    */
  def fatalErrorTests(eventLoopGroup: NioEventLoopGroup, interrupt: Boolean): List[Test] =
    val options = NettySyncServerOptions.default.copy(interruptServerLogicWhenRequestCancelled = interrupt)
    val config = NettyConfig.default
      .eventLoopGroup(eventLoopGroup)
      .randomPort
      .withDontShutdownEventLoopGroupOnClose
      .withGracefulShutdownTimeout(10.seconds)

    /** Returns the error with which the enclosing scope ended, and the server's port. */
    def runServer(es: ServerEndpoint[OxStreams & WebSockets, Identity]*)(body: NettySyncServerBinding => Unit): (Option[Throwable], Int) =
      runServerStoppedBy(start = server => server.start())(es*)(body)

    def runServerStoppedBy(start: NettySyncServer => Ox ?=> NettySyncServerBinding)(es: ServerEndpoint[OxStreams & WebSockets, Identity]*)(
        body: NettySyncServerBinding => Unit
    ): (Option[Throwable], Int) =
      var port = 0
      val scopeError =
        try
          supervised {
            val binding = start(NettySyncServer(options, config).addEndpoints(es.toList))
            port = binding.port
            body(binding)
            sleep(10.seconds)
          }
          None
        catch case e: Throwable => Some(e)
      (scopeError, port)

    def send(port: Int, path: String = ""): Future[Response[Either[String, String]]] =
      basicRequest.get(uri"http://localhost:$port/$path").send(backend).unsafeToFuture()

    // also fatal errors, which would otherwise abort the whole suite
    def tryAll[T](t: => T): Either[Throwable, T] =
      try Right(t)
      catch case e: Throwable => Left(e)

    List(
      Test(
        s"An OutOfMemoryError in server logic ends the enclosing scope, once a 500 is sent, and stops the server (interruption: $interrupt)"
      ) {
        val error = new OutOfMemoryError("boom")
        val response = scala.concurrent.Promise[Response[Either[String, String]]]()
        val (scopeError, port) = runServer(endpoint.get.out(stringBody).handleSuccess(_ => throw error)) { binding =>
          response.completeWith(send(binding.port))
        }
        scopeError shouldBe Some(error)
        connectionRefused(port).unsafeRunSync() shouldBe true
        response.future.map(_.code shouldBe StatusCode.InternalServerError)
      }, {
        val error = new OutOfMemoryError("boom")
        Test(
          s"An OutOfMemoryError ends the enclosing scope with it, also when the server is stopped in a finalizer (interruption: $interrupt)"
        ) {
          val (scopeError, _) =
            runServerStoppedBy(start = server => useInScope(server.start())(_.stop()))(
              endpoint.get.out(stringBody).handleSuccess(_ => throw error)
            ) { binding => send(binding.port).discard }
          scopeError shouldBe Some(error)
        }
      }, {
        val error = new OutOfMemoryError("boom")
        val requestReceived = new CountDownLatch(1)
        val failRequest = new CountDownLatch(1)
        val failing = endpoint.get.out(stringBody).handleSuccess { _ =>
          requestReceived.countDown()
          failRequest.await(10, TimeUnit.SECONDS).discard
          throw error
        }
        Test(s"An OutOfMemoryError in server logic while stopping ends the enclosing scope, and fails stop() (interruption: $interrupt)") {
          val response = scala.concurrent.Promise[Response[Either[String, String]]]()
          // not using IO or Future, which don't complete on fatal errors
          val stopResult = new CompletableFuture[Unit]()
          var requestArrived = false
          val (scopeError, _) = runServer(failing) { binding =>
            response.completeWith(send(binding.port))
            requestArrived = requestReceived.await(10, TimeUnit.SECONDS)
            Thread.startVirtualThread { () =>
              try stopResult.complete(binding.stop()).discard
              catch case e: Throwable => stopResult.completeExceptionally(e).discard
            }.discard
            awaitConnectionsRefused(binding.port).timeout(5.seconds).unsafeRunSync()
            failRequest.countDown()
          }
          assert(requestArrived)
          scopeError shouldBe Some(error)
          Try(stopResult.get(15, TimeUnit.SECONDS)).failed.map(_.getCause.getCause) shouldBe Success(error)
          response.future.map(_.code shouldBe StatusCode.InternalServerError)
        }
      },
      {
        val error = new OutOfMemoryError("boom")
        val slowReceived = new CountDownLatch(1)
        val slow = endpoint.get.in("slow").out(stringBody).handleSuccess { _ =>
          slowReceived.countDown()
          Thread.sleep(30000) // interrupted when the server's scope fails
          "done"
        }
        val failing = endpoint.get.in("fail").out(stringBody).handleSuccess(_ => throw error)
        Test(s"When the server's scope fails, the requests which it interrupts get a 500 (interruption: $interrupt)") {
          val slowResponse = scala.concurrent.Promise[Response[Either[String, String]]]()
          var slowArrived = false
          val (scopeError, _) = runServer(slow, failing) { binding =>
            slowResponse.completeWith(send(binding.port, "slow"))
            slowArrived = slowReceived.await(10, TimeUnit.SECONDS)
            send(binding.port, "fail").discard
          }
          assert(slowArrived)
          scopeError shouldBe Some(error)
          slowResponse.future.map(_.code shouldBe StatusCode.InternalServerError)
        }
      }
    ) ++ List(new StackOverflowError("boom"), new LinkageError("boom"), new InterruptedException("boom")).map { error =>
      val failing = endpoint.get.in(query[Boolean]("fail")).out(stringBody).handleSuccess(fail => if fail then throw error else "ok")
      Test(s"${error.getClass.getSimpleName} in server logic only fails the request (interruption: $interrupt)") {
        // fails instead of hanging; the scope fails if the server does
        val outcome = tryAll(timeout(20.seconds)(abandonOnInterrupt(supervised {
          val binding = NettySyncServer(options, config).addEndpoint(failing).start()
          rawSocket(binding.port)
            .use { socket =>
              for {
                _ <- sendRaw(socket, rawGet("/?fail=true"))
                response1 <- readRawResponse(socket)
                _ <- sendRaw(socket, rawGet("/?fail=false"))
                response2 <- readRawResponse(socket)
              } yield List(response1, response2)
            }
            .unsafeRunSync()
        })))
        outcome shouldBe Right(List((500, ""), (200, "ok")))
      }
    } ++ Option.when(interrupt) {
      val started = new CountDownLatch(1)
      val interrupted = new CountDownLatch(1)
      val slow = endpoint.get.in("slow").out(stringBody).handleSuccess { _ =>
        started.countDown()
        try
          Thread.sleep(15000)
          "done"
        catch
          case e: InterruptedException =>
            interrupted.countDown()
            throw e
      }
      val hello = endpoint.get.in("hello").out(stringBody).handleSuccess(_ => "ok")
      Test("A request cancelled by the client disconnecting, which interrupts its server logic, doesn't stop the server") {
        // fails instead of hanging; the scope fails if the server does
        val outcome = tryAll(timeout(20.seconds)(abandonOnInterrupt(supervised {
          val binding = NettySyncServer(options, config).addEndpoints(List(slow, hello)).start()
          rawSocket(binding.port)
            .use(socket => sendRaw(socket, rawGet("/slow")) >> IO.blocking(started.await(10, TimeUnit.SECONDS)))
            .void
            .unsafeRunSync()
          val wasInterrupted = interrupted.await(10, TimeUnit.SECONDS)
          sleep(1.second) // giving the InterruptedException time to reach the server
          (wasInterrupted, basicRequest.get(uri"http://localhost:${binding.port}/hello").send(backend).unsafeRunSync().body)
        })))
        outcome shouldBe Right((true, Right("ok")))
      }
    }

  /** Netty-only: RFC 9110 doesn't specify when exactly a 100 is sent with pipelining, or for a body that might be read later, and servers
    * differ. These test `TapirHttpStreamsServerHandler`, which is the same for all Netty interpreters, so they're run once, here, as they
    * need streamed bodies.
    */
  def expectContinueTests(
      createServerTest: CreateServerTest[Identity, OxStreams & WebSockets, NettySyncServerOptions, IdRoute],
      eventLoopGroup: NioEventLoopGroup
  ): List[Test] = {
    // not using `interpreter.route`, which creates the route in a scope which is already closed when streaming responses
    def testServer(name: String, es: List[ServerEndpoint[OxStreams & WebSockets, Identity]])(runTest: Int => IO[Assertion]): Test =
      Test(name) {
        supervised {
          val config =
            NettyConfig.default.eventLoopGroup(eventLoopGroup).randomPort.withDontShutdownEventLoopGroupOnClose.noGracefulShutdown
          val binding = NettySyncServer(config).addEndpoints(es).start()
          Future.successful(runTest(binding.port).unsafeRunSync())
        }
      }
    def chunk(s: String): Chunk[Byte] = Chunk.fromArray(s.getBytes(StandardCharsets.UTF_8))
    def await(latch: CountDownLatch): Unit = { val _ = latch.await(5, TimeUnit.SECONDS) }
    val textStream = streamBinaryBody(OxStreams)(CodecFormat.TextPlain())

    List(
      {
        val secondLogicStarted = new CountDownLatch(1)
        val firstResponseRelease = new CountDownLatch(1)

        // a known length, so that the connection is kept open after the response
        val first = endpoint.get
          .in("first")
          .out(header(HeaderNames.ContentLength, "2"))
          .out(textStream)
          .handleSuccess(_ =>
            Flow.usingEmit { emit =>
              emit(chunk("a"))
              await(firstResponseRelease)
              emit(chunk("b"))
            }
          )
        val echo = endpoint.post
          .in("echo")
          .in(textStream)
          .out(textStream)
          .handleSuccess { body =>
            secondLogicStarted.countDown()
            body
          }

        testServer("send 100 Continue for a pipelined request only after the preceding response", List(first, echo)) { port =>
          val firstRequest = s"GET /first HTTP/1.1\r\nHost: localhost:$port\r\n\r\n"
          val secondBody = "Sweet"
          val secondRequestHead =
            s"POST /echo HTTP/1.1\r\nHost: localhost:$port\r\nContent-Length: ${secondBody.length}\r\nExpect: 100-continue\r\n\r\n"

          rawSocket(port).use { socket =>
            for {
              _ <- sendRaw(socket, (firstRequest + secondRequestHead).getBytes(StandardCharsets.UTF_8))
              // giving the server time to handle the second request, while the first response is still being written
              _ <- IO.blocking(await(secondLogicStarted)) >> IO.sleep(500.millis) >> IO(firstResponseRelease.countDown())
              firstResponse <- readRawResponse(socket)
              continue <- readRawResponse(socket)
              _ <- sendRaw(socket, secondBody.getBytes(StandardCharsets.UTF_8))
              secondResponse <- readRawResponse(socket)
            } yield List(firstResponse, continue, secondResponse) shouldBe List((200, "ab"), (100, ""), (200, secondBody))
          }
        }
      }, {
        val secondLogicStarted = new CountDownLatch(1)

        // the body is not read, as otherwise `HttpStreamsServerHandler` sends a 100 for the newest request
        val first = endpoint.post
          .in("first")
          .in(textStream)
          .out(header(HeaderNames.ContentLength, "2")) // a known length, so that the connection is kept open after the response
          .out(textStream)
          // writing the response once the second request is handled, as only then a 100 might be sent for it
          .handleSuccess { _ =>
            await(secondLogicStarted)
            Flow.fromValues(chunk("ab"))
          }
        val second = endpoint.post
          .in("second")
          .out(textStream)
          .handleSuccess { _ =>
            secondLogicStarted.countDown()
            Flow.fromValues(chunk("ok"))
          }

        testServer(
          "don't send 100 Continue for a pipelined request because a preceding one might read its body after the response headers",
          List(first, second)
        ) { port =>
          val firstRequest = s"POST /first HTTP/1.1\r\nHost: localhost:$port\r\nContent-Length: 5\r\n\r\nSweet"
          val secondRequestHead = s"POST /second HTTP/1.1\r\nHost: localhost:$port\r\nContent-Length: 4\r\nExpect: 100-continue\r\n\r\n"

          rawSocket(port).use { socket =>
            for {
              _ <- sendRaw(socket, (firstRequest + secondRequestHead).getBytes(StandardCharsets.UTF_8))
              firstResponse <- readRawResponse(socket)
              secondResponse <- readRawResponse(socket)
              connectionClosed <- IO.blocking(socket.getInputStream.read() == -1)
            } yield (firstResponse, secondResponse, connectionClosed) shouldBe (((200, "ab"), (200, "ok"), true))
          }
        }
      },
      createServerTest.testServerLogic(
        endpoint.post.in("expect").in(textStream).out(stringBody).handleSuccess(_ => "ok"),
        "respond without 100 Continue, and close the connection, if a streamed request body is not read before a complete response"
      ) { (_, baseUri) =>
        val port = baseUri.port.get
        val requestHead = s"POST /expect HTTP/1.1\r\nHost: localhost:$port\r\nContent-Length: 4\r\nExpect: 100-continue\r\n\r\n"
        rawSocket(port).use { socket =>
          for {
            _ <- sendRaw(socket, requestHead.getBytes(StandardCharsets.UTF_8))
            response <- readRawResponse(socket)
            connectionClosed <- IO.blocking(socket.getInputStream.read() == -1)
          } yield (response, connectionClosed) shouldBe (((200, "ok"), true))
        }
      }
    )
  }
}

class NettySyncCreateServerTest(
    backend: WebSocketStreamBackend[IO, Fs2Streams[IO]],
    interpreter: NettySyncTestServerInterpreter
) extends CreateServerTest[Identity, OxStreams & WebSockets, NettySyncServerOptions, IdRoute] {

  private val logger = LoggerFactory.getLogger(getClass.getName)

  override def testServer[I, E, O](
      e: PublicEndpoint[I, E, O, OxStreams & WebSockets],
      testNameSuffix: String = "",
      interceptors: Interceptors = identity
  )(
      fn: I => Identity[Either[E, O]]
  )(runTest: (WebSocketStreamBackend[IO, Fs2Streams[IO]], Uri) => IO[Assertion]): Test = {
    testServerLogic(e.serverLogic(fn), testNameSuffix, interceptors)(runTest)
  }

  override def testServerLogic(
      e: ServerEndpoint[OxStreams & WebSockets, Identity],
      testNameSuffix: String = "",
      interceptors: Interceptors = identity
  )(
      runTest: (WebSocketStreamBackend[IO, Fs2Streams[IO]], Uri) => IO[Assertion]
  ): Test = {
    testServerLogicWithStop(e, testNameSuffix, interceptors)((_: IO[Unit]) => runTest)
  }

  override def testServerLogicWithStop(
      e: ServerEndpoint[OxStreams & WebSockets, Identity],
      testNameSuffix: String = "",
      interceptors: Interceptors = identity,
      gracefulShutdownTimeout: Option[FiniteDuration] = None
  )(
      runTest: IO[Unit] => (WebSocketStreamBackend[IO, Fs2Streams[IO]], Uri) => IO[Assertion]
  ): Test = {
    Test(
      e.showDetail + (if (testNameSuffix == "") "" else " " + testNameSuffix)
    ) {
      supervised {
        val binding = interpreter.scopedServerWithInterceptorsStop(e, interceptors, gracefulShutdownTimeout)
        val assertion: Assertion =
          runTest(IO.blocking(binding.stop()))(backend, uri"http://localhost:${binding.port}")
            .guarantee(IO(logger.info(s"Test completed on port ${binding.port}")))
            .unsafeRunSync()
        Future.successful(assertion)
      }
    }
  }

  override def testServerWithStop(name: String, r: => IdRoute, gracefulShutdownTimeout: Option[FiniteDuration])(
      runTest: IO[Unit] => (WebSocketStreamBackend[IO, Fs2Streams[IO]], Uri) => IO[Assertion]
  ): Test = throw new UnsupportedOperationException

  override def testServer(name: String, r: => IdRoute)(
      runTest: (WebSocketStreamBackend[IO, Fs2Streams[IO]], Uri) => IO[Assertion]
  ): Test =
    Test(name) {
      supervised {
        val binding = interpreter.scopedServerWithRouteStop(r)
        val assertion: Assertion =
          runTest(backend, uri"http://localhost:${binding.port}")
            .guarantee(IO(logger.info(s"Test completed on port ${binding.port}")))
            .unsafeRunSync()
        Future.successful(assertion)
      }
    }
}
