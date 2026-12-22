package sttp.tapir.server.nativeio.internal

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.file.Files
import scala.util.Using
import scala.util.control.NonFatal

import ox.Chunk
import ox.flow.Flow
import sttp.tapir.server.nativeio.OxStreams
import sttp.capabilities.StreamMaxLengthExceededException
import sttp.shared.Identity
import sttp.tapir.{FileRange, InputStreamRange, RawBodyType, TapirFile}
import sttp.tapir.model.ServerRequest
import sttp.tapir.server.interpreter.{RawValue, RequestBody}
import sttp.tapir.server.model.InvalidMultipartBodyException

import net.reactivecore.nativeio.ByteReader
import net.reactivecore.nativeio.http.Request

/** Reads request bodies for tapir: as text, bytes, streams, flows, files or multipart.
  *
  * @param createFile
  *   creates the file a file body is written to
  * @param deleteFile
  *   deletes such a file when writing it fails
  */
private[nativeio] final class TapirRequestBody(createFile: ServerRequest => TapirFile, deleteFile: TapirFile => Unit)
    extends RequestBody[Identity, OxStreams] {
  val streams: OxStreams = OxStreams

  def toRaw[R](serverRequest: ServerRequest, bodyType: RawBodyType[R], maxBytes: Option[Long]): RawValue[R] = {
    val stream = TapirRequestBody.stream(serverRequest, maxBytes)
    bodyType match {
      case multipart: RawBodyType.MultipartBody =>
        new MultipartRequestBody(serverRequest, multipart, this, deleteFile).read(stream)
      case _ =>
        value(serverRequest, bodyType, stream, RequestBody.requestCharset(serverRequest))
    }
  }

  /** Returns the bytes of `stream` as a value of `bodyType`.
    *
    * @param charset
    *   the charset of a text, instead of the one of `bodyType`
    * @throws sttp.tapir.server.model.InvalidMultipartBodyException
    *   for multipart body types
    */
  private[nativeio] def value[R](
      serverRequest: ServerRequest,
      bodyType: RawBodyType[R],
      stream: InputStream,
      charset: Option[Charset]
  ): RawValue[R] = {
    bodyType match {
      case RawBodyType.StringBody(default)  => RawValue(new String(stream.readAllBytes(), charset.getOrElse(default)))
      case RawBodyType.ByteArrayBody        => RawValue(stream.readAllBytes())
      case RawBodyType.ByteBufferBody       => RawValue(ByteBuffer.wrap(stream.readAllBytes()))
      case RawBodyType.InputStreamBody      => RawValue(stream)
      case RawBodyType.InputStreamRangeBody => RawValue(InputStreamRange(() => stream))
      case RawBodyType.FileBody             =>
        val file = createFile(serverRequest)
        try {
          Using.resources(stream, Files.newOutputStream(file.toPath))((source, target) => source.transferTo(target))
        } catch {
          case NonFatal(e) =>
            deleteFile(file)
            throw e
        }
        RawValue(FileRange(file), Seq(FileRange(file)))
      case _: RawBodyType.MultipartBody => throw InvalidMultipartBodyException("Nested multipart bodies")
    }
  }

  def toStream(serverRequest: ServerRequest, maxBytes: Option[Long]): Flow[Chunk[Byte]] = {
    Flow.fromInputStream(TapirRequestBody.stream(serverRequest, maxBytes))
  }
}

private[nativeio] object TapirRequestBody {

  /** Returns the body of `serverRequest` as a stream of at most `maxBytes`. */
  private def stream(serverRequest: ServerRequest, maxBytes: Option[Long]): InputStream = {
    new BodyInputStream(serverRequest.underlying.asInstanceOf[Request].body, maxBytes)
  }
}

/** A request body as an `InputStream`.
  *
  * @param maxBytes
  *   the most bytes to read; more fail with `StreamMaxLengthExceededException`
  */
private[nativeio] final class BodyInputStream(body: ByteReader, maxBytes: Option[Long]) extends InputStream {
  private var total = 0L

  override def read(): Int = {
    val single = new Array[Byte](1)
    if (read(single, 0, 1) < 0) -1 else single(0) & 0xff
  }

  override def read(buffer: Array[Byte], offset: Int, length: Int): Int = {
    val count = body.read(buffer, offset, length)
    if (count > 0) {
      total += count
      maxBytes.filter(total > _).foreach { max =>
        throw StreamMaxLengthExceededException(max)
      }
    }
    count
  }
}
