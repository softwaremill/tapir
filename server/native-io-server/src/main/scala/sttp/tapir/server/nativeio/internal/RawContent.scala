package sttp.tapir.server.nativeio.internal

import java.io.{ByteArrayInputStream, EOFException, FileInputStream, InputStream}
import scala.util.Using
import scala.util.control.NonFatal

import sttp.tapir.{RangeValue, RawBodyType}

import net.reactivecore.nativeio.ByteWriter

/** The bytes of a raw tapir value in a response.
  *
  * @param open
  *   opens a stream of the bytes, positioned at their start
  * @param length
  *   how many bytes are sent, when known; the stream may hold more
  */
private[nativeio] final case class RawContent(open: () => InputStream, length: Option[Long]) {

  /** Opens the bytes, copies them to `writer` and closes their stream. */
  def copyTo(writer: ByteWriter): Unit = Using.resource(open())(copy(_, writer))

  /** Copies the bytes from `opened`, a stream returned by `open`, to `writer`. */
  def copy(opened: InputStream, writer: ByteWriter): Unit = {
    val buffer = new Array[Byte](RawContent.BufferSize)
    var left = length.getOrElse(Long.MaxValue)
    var count = 0
    while (left > 0 && count >= 0) {
      count = opened.read(buffer, 0, math.min(buffer.length.toLong, left).toInt)
      if (count > 0) {
        writer.write(buffer, 0, count)
        left -= count
      }
    }
  }
}

private[nativeio] object RawContent {

  /** Bytes copied from a stream at once. */
  val BufferSize: Int = 8192

  /** Returns the bytes of `value`.
    *
    * @throws UnsupportedOperationException
    *   for multipart values
    */
  def apply[R](value: R, bodyType: RawBodyType[R]): RawContent = {
    bytes(value, bodyType).fold(streamed(value, bodyType)) { array =>
      RawContent(() => new ByteArrayInputStream(array), Some(array.length.toLong))
    }
  }

  /** Returns the bytes of `value` when it is held in memory: text, a byte array or a byte buffer. */
  def bytes[R](value: R, bodyType: RawBodyType[R]): Option[Array[Byte]] = {
    bodyType match {
      case RawBodyType.StringBody(charset) => Some(value.getBytes(charset))
      case RawBodyType.ByteArrayBody       => Some(value)
      case RawBodyType.ByteBufferBody      =>
        val source = value.duplicate()
        val array = new Array[Byte](source.remaining())
        source.get(array)
        Some(array)
      case _ => None
    }
  }

  private def streamed[R](value: R, bodyType: RawBodyType[R]): RawContent = {
    bodyType match {
      case RawBodyType.InputStreamBody      => RawContent(() => value, None)
      case RawBodyType.InputStreamRangeBody => ofRange(value.inputStream, value.range)
      case RawBodyType.FileBody             => ofRange(() => new FileInputStream(value.file), value.range)
      case _                                => throw new UnsupportedOperationException(s"No content of $bodyType")
    }
  }

  /** Returns the bytes in `range` of what `open` returns, all without a range.
    *
    * @throws java.io.EOFException
    *   when opened and the stream ends before the start of `range`
    */
  private def ofRange(open: () => InputStream, range: Option[RangeValue]): RawContent = {
    val bounds = range.flatMap(_.startAndEnd)
    RawContent(
      () => {
        val stream = open()
        try {
          skipFully(stream, bounds.fold(0L)(_._1))
        } catch {
          case NonFatal(e) =>
            stream.close()
            throw e
        }
        stream
      },
      bounds.map { case (start, end) => end - start }
    )
  }

  private def skipFully(stream: InputStream, count: Long): Unit = {
    var left = count
    while (left > 0) {
      val skipped = stream.skip(left)
      if (skipped > 0) {
        left -= skipped
      } else if (stream.read() >= 0) {
        left -= 1
      } else {
        throw new EOFException(s"The stream ended $left bytes before the start of the range")
      }
    }
  }
}
