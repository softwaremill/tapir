package sttp.tapir.server.nativeio

import sttp.capabilities.WebSockets
import sttp.model.{HeaderNames, StatusCode}
import sttp.monad.{IdentityMonad, MonadError}
import sttp.shared.Identity
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.interceptor.RequestResult
import sttp.tapir.server.interpreter.{BodyListener, PrepareServerEndpoints, ServerInterpreter}
import sttp.tapir.server.model.ServerResponse
import sttp.tapir.server.nativeio.internal.{ResponseBody, TapirBodyListener, TapirRequest, TapirRequestBody, TapirToResponseBody}

import net.reactivecore.nativeio.http.{RequestHead, ResponseHead}
import net.reactivecore.nativeio.http.server.{HttpHandler, ResponseSender}
import net.reactivecore.nativeio.http.websocket.{HandshakeAnswer, WebSocketHandshake}

/** Answers the requests of an HTTP server with tapir endpoints. */
object NativeIoSyncServerInterpreter {

  /** Returns a handler that answers requests with the first matching endpoint. A request without one gets `404 Not Found`, unless an
    * interceptor answers it; one whose URI or `Host` header is invalid gets `400 Bad Request`.
    *
    * @param endpoints
    *   the endpoints, tried in order
    * @param options
    *   tapir's interceptors
    * @return
    *   the handler, for an [[net.reactivecore.nativeio.http.server.HttpServer]]
    */
  def apply(
      endpoints: List[ServerEndpoint[OxStreams & WebSockets, Identity]],
      options: NativeIoSyncServerOptions = NativeIoSyncServerOptions.default
  ): HttpHandler = {
    given MonadError[Identity] = IdentityMonad
    given BodyListener[Identity, ResponseBody] = TapirBodyListener
    val interpreter = new ServerInterpreter[OxStreams & WebSockets, Identity, ResponseBody, OxStreams](
      PrepareServerEndpoints(endpoints),
      new TapirRequestBody(options.createFile, options.deleteFile),
      new TapirToResponseBody(options.webSocket),
      options.interceptors,
      options.deleteFile
    )
    (connection, request, response) => {
      TapirRequest.from(connection, request) match {
        case Left(_)             => response.write(ResponseHead(StatusCode.BadRequest))
        case Right(tapirRequest) =>
          interpreter(tapirRequest) match {
            case RequestResult.Response(result, _) => send(request.head, result, response)
            case RequestResult.Failure(_)          => response.write(ResponseHead(StatusCode.NotFound))
          }
      }
    }
  }

  /** Sends `result`; the connection chooses the `Transfer-Encoding`. */
  private def send(request: RequestHead, result: ServerResponse[ResponseBody], response: ResponseSender): Unit = {
    val head = ResponseHead(result.code, result.headers.filterNot(_.is(HeaderNames.TransferEncoding)))
    result.body match {
      case None                         => response.write(head)
      case Some(body) if body.webSocket => openWebSocket(request, head, body, response)
      case Some(body)                   => body.send(head, response)
    }
  }

  /** Answers a WebSocket handshake: refuses an invalid one, or accepts it with the endpoint's headers and subprotocol and runs the
    * WebSocket.
    */
  private def openWebSocket(
      request: RequestHead,
      head: ResponseHead,
      body: ResponseBody,
      response: ResponseSender
  ): Unit = {
    val subprotocol = head.header(HeaderNames.SecWebSocketProtocol)
    WebSocketHandshake.accept(request, offered => subprotocol.filter(offered.contains)) match {
      case HandshakeAnswer.Refused(refusal)   => body.send(refusal, response)
      case HandshakeAnswer.Accepted(accepted) =>
        val own = head.headers.filterNot(header =>
          header.is(HeaderNames.SecWebSocketProtocol) ||
            accepted.header(header.name).isDefined
        )
        body.send(accepted.copy(headers = accepted.headers ++ own), response)
    }
  }
}
