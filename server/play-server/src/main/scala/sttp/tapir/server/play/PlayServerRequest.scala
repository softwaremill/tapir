package sttp.tapir.server.play

import play.api.mvc.RequestHeader
import play.utils.UriEncoding
import sttp.model.{Header, Method, QueryParams, Uri}
import sttp.tapir.{AttributeKey, AttributeMap}
import sttp.tapir.model.{ConnectionInfo, ServerRequest}

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import scala.collection.immutable._

private[play] case class PlayServerRequest(
    requestHeader: RequestHeader,
    requestWithContext: RequestHeader,
    attributes: AttributeMap = AttributeMap.Empty
) extends ServerRequest {
  override lazy val method: Method = Method(requestHeader.method.toUpperCase)
  override def protocol: String = requestHeader.version
  override lazy val showShort: String = s"$method ${requestHeader.target.path}${requestHeader.target.uriString.split('?').mkString("?")}"
  override lazy val uri: Uri = Uri.unsafeParse(requestHeader.uri)
  override lazy val connectionInfo: ConnectionInfo =
    ConnectionInfo(None, Some(new InetSocketAddress(requestHeader.connection.remoteAddress, 0)), Some(requestHeader.secure))
  override lazy val headers: Seq[Header] = requestHeader.headers.headers.map { case (k, v) => Header(k, v) }.toList
  override lazy val queryParameters: QueryParams = QueryParams.fromMultiMap(requestHeader.queryString)
  override lazy val pathSegments: List[String] = {
    val segments = requestHeader.path.dropWhile(_ == '/').split("/").toList.map(UriEncoding.decodePathSegment(_, StandardCharsets.UTF_8))
    if (segments == List("")) Nil else segments // representing the root path as an empty list
  }

  override def attribute[T](k: AttributeKey[T]): Option[T] = attributes.get(k)
  override def attribute[T](k: AttributeKey[T], v: T): PlayServerRequest = copy(attributes = attributes.put(k, v))

  override def underlying: Any = requestWithContext
  override def withUnderlying(underlying: Any): ServerRequest =
    new PlayServerRequest(requestHeader, requestWithContext = underlying.asInstanceOf[RequestHeader], attributes)
}
