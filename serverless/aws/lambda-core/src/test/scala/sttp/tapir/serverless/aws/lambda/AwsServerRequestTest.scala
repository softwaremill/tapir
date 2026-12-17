package sttp.tapir.serverless.aws.lambda

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import sttp.model.Uri

class AwsServerRequestTest extends AnyFunSuite with Matchers {
  private def request(domainName: Option[String]): AwsServerRequest = AwsServerRequest(
    AwsRequest(
      rawPath = "/a/b%20c",
      rawQueryString = "x=1&y=2",
      headers = Map("x-forwarded-proto" -> "https"),
      requestContext = AwsRequestContext(domainName, AwsHttp("GET", "/a/b c", "HTTP/1.1", "127.0.0.1", "test")),
      body = None,
      isBase64Encoded = false
    )
  )

  test("uri includes the scheme and host when the domain name is present") {
    request(Some("example.com")).uri shouldBe Uri.unsafeParse("https://example.com/a/b%20c?x=1&y=2")
  }

  test("uri is relative when the domain name is missing") {
    val r = request(None)
    r.uri shouldBe Uri.unsafeParse("/a/b%20c?x=1&y=2")
    r.uri.pathSegments.segments.map(_.v).toList shouldBe List("a", "b c")
    r.queryParameters.toMultiSeq shouldBe List("x" -> List("1"), "y" -> List("2"))
  }
}
