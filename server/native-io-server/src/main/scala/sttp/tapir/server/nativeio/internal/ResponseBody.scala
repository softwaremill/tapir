package sttp.tapir.server.nativeio.internal

import java.nio.charset.Charset
import scala.util.Using

import ox.Chunk
import ox.flow.Flow
import sttp.tapir.server.nativeio.OxStreams
import sttp.model.{HasHeaders, Header, HeaderNames, StatusCode}
import sttp.tapir.{CodecFormat, RawBodyType, WebSocketBodyOutput}
import sttp.tapir.server.interpreter.ToResponseBody

import net.reactivecore.nativeio.http.{BodyWriter, ResponseHead}
import net.reactivecore.nativeio.http.server.ResponseSender
import net.reactivecore.nativeio.http.websocket.WebSocketOptions

/** The body of a response.
  *
  * @param send
  *   sends the complete response with the given head
  * @param webSocket
  *   whether `send` expects the head that accepts a WebSocket handshake, and runs the WebSocket
  */
private[nativeio] final case class ResponseBody(send: (ResponseHead, ResponseSender) => Unit, webSocket: Boolean = false)

private[nativeio] object ResponseBody {

  /** Returns a body of `bytes`, sent as a complete response. */
  def of(bytes: Array[Byte]): ResponseBody = ResponseBody((head, sender) => sender.write(head, bytes))

  /** Returns a streamed body of `content`, opened when sent, before the head. */
  def of(content: RawContent): ResponseBody = {
    ResponseBody((head, sender) => {
      Using.resource(content.open()) { opened =>
        streamed(content.length)(writer => content.copy(opened, writer)).send(head, sender)
      }
    })
  }

  /** Returns a streamed body that runs `flow` and sends each chunk to the client as it is emitted. */
  def of(flow: Flow[Chunk[Byte]]): ResponseBody = streamed(None) { writer =>
    flow.runForeach(chunk => {
      val bytes = chunk.toArray
      writer.write(bytes, 0, bytes.length)
      writer.flush()
    })
  }

  /** Returns a body written piece by piece by `write`, which may still read the request body; `length` is declared when known and the
    * status allows a body.
    */
  def streamed(length: Option[Long])(write: BodyWriter => Unit): ResponseBody = {
    ResponseBody((head, sender) => {
      val declared = length.filter(_ => declaresLength(head)).map(Header.contentLength)
      val writer = sender.start(head.copy(headers = head.headers ++ declared))
      write(writer)
      writer.finish()
    })
  }

  /** Whether `head` gets a `Content-Length` of its body: it has none yet and its status allows a body. */
  private def declaresLength(head: ResponseHead): Boolean = {
    head.header(HeaderNames.ContentLength).isEmpty && head.status != StatusCode.NoContent &&
    head.status != StatusCode.NotModified
  }

}

/** Turns tapir's response values into [[ResponseBody]].
  *
  * @param webSocket
  *   the options of WebSockets
  */
private[nativeio] final class TapirToResponseBody(webSocket: WebSocketOptions) extends ToResponseBody[ResponseBody, OxStreams] {
  val streams: OxStreams = OxStreams

  def fromRawValue[R](value: R, headers: HasHeaders, format: CodecFormat, bodyType: RawBodyType[R]): ResponseBody = {
    bodyType match {
      case multipart: RawBodyType.MultipartBody => MultipartResponseBody(value, multipart)
      case _                                    =>
        RawContent.bytes(value, bodyType).fold(ResponseBody.of(RawContent(value, bodyType)))(ResponseBody.of)
    }
  }

  def fromStreamValue(
      value: Flow[Chunk[Byte]],
      headers: HasHeaders,
      format: CodecFormat,
      charset: Option[Charset]
  ): ResponseBody = {
    ResponseBody.of(value)
  }

  def fromWebSocketPipe[REQ, RESP](
      pipe: streams.Pipe[REQ, RESP],
      output: WebSocketBodyOutput[streams.Pipe[REQ, RESP], REQ, RESP, ?, OxStreams]
  ): ResponseBody = {
    TapirWebSocket.body(pipe, output, webSocket)
  }
}
