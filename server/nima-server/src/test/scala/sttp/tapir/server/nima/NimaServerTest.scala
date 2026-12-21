package sttp.tapir.server.nima

import cats.effect.{IO, Resource}
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import sttp.shared.Identity
import sttp.tapir._
import sttp.tapir.server.nima.internal.idMonad
import sttp.tapir.server.tests._
import sttp.tapir.tests.{Test, TestSuite}

import java.nio.charset.StandardCharsets

class NimaServerTest extends TestSuite with EitherValues with Matchers {
  override def tests: Resource[IO, List[Test]] =
    backendResource.flatMap { backend =>
      Resource
        .eval(IO.delay {
          val interpreter = new NimaTestServerInterpreter()
          val createServerTest = new DefaultCreateServerTest(backend, interpreter)
          // TODO uncomment static content tests when Nima starts to correctly support '*' in accept-encoding
          new ServerBasicTests(createServerTest, interpreter, invulnerableToUnsanitizedHeaders = false, maxContentLength = false).tests() ++
            new AllServerTests(createServerTest, interpreter, backend, basic = false, multipart = false, staticContent = false).tests() ++
            List(
              createServerTest.testServerLogic(
                endpoint.get.in("p").in(extractFromRequest(_.uri.toString)).out(stringBody).serverLogicSuccess[Identity](identity),
                "uri is relative when the Host header is empty"
              ) { (_, baseUri) =>
                rawSocket(baseUri.port.get).use { socket =>
                  val request = "GET /p?x=1 HTTP/1.1\r\nHost: \r\n\r\n".getBytes(StandardCharsets.US_ASCII)
                  sendRaw(socket, request) >> readRawResponse(socket).map(_ shouldBe ((200, "/p?x=1")))
                }
              }
            )
        })
    }
}
