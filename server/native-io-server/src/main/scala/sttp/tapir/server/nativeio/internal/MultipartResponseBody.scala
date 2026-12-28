package sttp.tapir.server.nativeio.internal

import sttp.model.{Header, HeaderNames, MediaType}
import sttp.tapir.{RawBodyType, RawPart}

import net.reactivecore.nativeio.http.multipart.{Multipart, MultipartWriter}

/** Multipart response bodies for tapir. */
private[nativeio] object MultipartResponseBody {

  /** Returns a streamed body of the parts `bodyType` declares, the others are left out; the `Content-Type` of the head gets a new boundary
    * unless it has one.
    */
  def apply(parts: Seq[RawPart], bodyType: RawBodyType.MultipartBody): ResponseBody = {
    ResponseBody((head, sender) => {
      val (boundary, withBoundaryHeaders) = withBoundary(head.headers)
      val body = ResponseBody.streamed(None) { writer =>
        val multipart = new MultipartWriter(writer, boundary)
        parts.foreach { part =>
          bodyType.partType(part.name).foreach { partType =>
            content(part.body, partType).copyTo(multipart.startPart(headers(part)))
          }
        }
        multipart.finish()
      }
      body.send(head.copy(headers = withBoundaryHeaders), sender)
    })
  }

  /** Returns the boundary of the `Content-Type` in `headers`, and `headers` with it. A missing boundary is made up, a missing type is
    * `multipart/form-data`.
    */
  private def withBoundary(headers: Seq[Header]): (String, Seq[Header]) = {
    val declared = headers.find(_.is(HeaderNames.ContentType)).map(_.value)
    declared.flatMap(Multipart.boundary) match {
      case Some(existing) => (existing, headers)
      case None           =>
        val added = Multipart.newBoundary()
        val mediaType = declared.flatMap(MediaType.parse(_).toOption).getOrElse(MediaType.MultipartFormData)
        val parameters = mediaType.otherParameters.filterNot(_._1.equalsIgnoreCase("boundary"))
        val typed = mediaType.copy(otherParameters = parameters + ("boundary" -> added))
        (added, headers.filterNot(_.is(HeaderNames.ContentType)) :+ Header.contentType(typed))
    }
  }

  /** The `Content-Disposition` and the other headers of `part`. */
  private def headers(part: RawPart): Seq[Header] = {
    Header(HeaderNames.ContentDisposition, part.contentDispositionHeaderValue) +:
      part.headers.filterNot(_.is(HeaderNames.ContentDisposition))
  }

  private def content[R](body: Any, bodyType: RawBodyType[R]): RawContent = RawContent(body.asInstanceOf[R], bodyType)
}
