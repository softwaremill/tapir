package sttp.tapir.server.nativeio.internal

import java.io.{ByteArrayInputStream, InputStream}
import java.nio.charset.Charset
import scala.util.Try
import scala.util.control.NonFatal

import sttp.model.{HeaderNames, MediaType, Part}
import sttp.tapir.{RawBodyType, RawPart, TapirFile}
import sttp.tapir.model.ServerRequest
import sttp.tapir.server.interpreter.RawValue
import sttp.tapir.server.model.InvalidMultipartBodyException

import net.reactivecore.nativeio.http.multipart.{Multipart, MultipartException, MultipartReader, PartReader}

/** Reads a multipart request body for tapir: the parts `bodyType` declares, as their raw types; other parts are skipped.
  *
  * @param body
  *   reads the value of each part
  * @param deleteFile
  *   deletes the files of parts read before a failure
  */
private[nativeio] final class MultipartRequestBody(
    serverRequest: ServerRequest,
    bodyType: RawBodyType.MultipartBody,
    body: TapirRequestBody,
    deleteFile: TapirFile => Unit
) {

  /** Reads the parts from `stream`.
    *
    * @throws InvalidMultipartBodyException
    *   when the body is malformed or has no valid boundary
    */
  def read(stream: InputStream): RawValue[Seq[RawPart]] = {
    val boundary = serverRequest.contentType.flatMap(Multipart.boundary).getOrElse {
      throw InvalidMultipartBodyException("Missing or invalid multipart boundary")
    }
    val reader = new MultipartReader((buffer, offset, length) => stream.read(buffer, offset, length), boundary)
    val parts = Seq.newBuilder[RawValue[RawPart]]
    try {
      Iterator.continually(reader.next()).takeWhile(_.isDefined).flatten.foreach { part =>
        for (name <- part.name; partType <- bodyType.partType(name)) {
          parts += rawPart(name, part, partType)
        }
      }
    } catch {
      case NonFatal(e) =>
        parts.result().flatMap(_.createdFiles).foreach(file => deleteFile(file.file))
        throw e match {
          case malformed: MultipartException => InvalidMultipartBodyException(malformed)
          case other                         => other
        }
    }
    val values = parts.result()
    RawValue(values.map(_.value), values.flatMap(_.createdFiles))
  }

  private def rawPart[R](name: String, part: PartReader, partType: RawBodyType[R]): RawValue[RawPart] = {
    val source = new BodyInputStream(part, None)
    val stream = partType match {
      case RawBodyType.InputStreamBody | RawBodyType.InputStreamRangeBody =>
        new ByteArrayInputStream(source.readAllBytes())
      case _ => source
    }
    val raw = body.value(serverRequest, partType, stream, charset(part))
    val disposition = part.fileName.map(Part.FileNameDispositionParam -> _).toMap
    val headers = part.headers.filterNot(_.is(HeaderNames.ContentDisposition))
    RawValue(Part(name, raw.value, disposition, headers), raw.createdFiles)
  }

  /** The supported charset of the `Content-Type` of `part`, if any. */
  private def charset(part: PartReader): Option[Charset] = {
    part.headers
      .find(_.is(HeaderNames.ContentType))
      .flatMap(header => MediaType.parse(header.value).toOption)
      .flatMap(_.charset)
      .flatMap(name => Try(Charset.forName(name)).toOption)
  }
}
