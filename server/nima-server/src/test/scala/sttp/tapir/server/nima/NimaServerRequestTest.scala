package sttp.tapir.server.nima

import io.helidon.common.uri.UriQuery
import io.helidon.http.{HttpPrologue, Method, RoutedPath}
import io.helidon.webserver.http.{ServerRequest => HelidonServerRequest}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sttp.tapir.server.nima.internal.NimaServerRequest

import java.lang.reflect.{InvocationHandler, Proxy}
import scala.reflect.ClassTag

// newer Helidon versions reject some of these requests before they reach the handler, hence testing without a server
class NimaServerRequestTest extends AnyFlatSpec with Matchers {
  it should "create an absolute uri" in {
    uri(authority = "localhost:8080", path = "/p", query = "x=1") shouldBe "http://localhost:8080/p?x=1"
  }

  it should "create a relative uri when the Host header is empty" in {
    uri(authority = "", path = "/p", query = "x=1") shouldBe "/p?x=1"
  }

  it should "include the fragment in the uri" in {
    uri(authority = "", path = "/p", query = "x=1", fragment = Some("f")) shouldBe "/p?x=1#f"
  }

  private def uri(authority: String, path: String, query: String, fragment: Option[String] = None): String = {
    val target = s"$path?$query${fragment.fold("")("#" + _)}"
    val prologue = HttpPrologue.create("HTTP/1.1", "http", "1.1", Method.GET, target, false)
    val routedPath = stub[RoutedPath]("rawPath" -> path)
    val request =
      stub[HelidonServerRequest]("prologue" -> prologue, "authority" -> authority, "path" -> routedPath, "query" -> UriQuery.create(query))
    NimaServerRequest(request).uri.toString
  }

  private def stub[T](results: (String, AnyRef)*)(implicit ct: ClassTag[T]): T = {
    val handler: InvocationHandler = (_, method, _) => results.toMap.apply(method.getName)
    Proxy.newProxyInstance(getClass.getClassLoader, Array[Class[?]](ct.runtimeClass), handler).asInstanceOf[T]
  }
}
