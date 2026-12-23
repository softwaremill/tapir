package sttp.tapir.server.nativeio.internal

import java.io.IOException
import scala.util.control.NonFatal

import ox.{forever, forkDiscard, sleep, supervised, timeoutOption}
import ox.channels.Channel
import ox.flow.Flow
import sttp.tapir.server.nativeio.OxStreams
import sttp.model.{HeaderNames, StatusCode}
import sttp.tapir.{DecodeResult, WebSocketBodyOutput}
import sttp.tapir.model.WebSocketFrameDecodeFailure
import sttp.ws.{WebSocketClosed, WebSocketFrame}

import net.reactivecore.nativeio.http.websocket.{WebSocket, WebSocketOptions}

/** Runs tapir's WebSocket pipes. */
private[nativeio] object TapirWebSocket {

  /** Close code of a pipe that failed: an unexpected condition. */
  private val InternalError = 1011

  /** Close code of a server that stops: going away. */
  private val GoingAway = 1001

  /** Returns a body that switches to a WebSocket with a head of status 101, and runs `pipe` on it until either side closes; with another
    * head, it sends that response only. The pipe's input is read as the pipe consumes it.
    *
    * @param output
    *   the endpoint's options: fragments, pings, pongs and close frames
    */
  def body[REQ, RESP](
      pipe: Flow[REQ] => Flow[RESP],
      output: WebSocketBodyOutput[?, REQ, RESP, ?, OxStreams],
      options: WebSocketOptions
  ): ResponseBody = {
    ResponseBody(
      (head, sender) => {
        if (head.status != StatusCode.SwitchingProtocols) {
          sender.write(head)
        } else {
          val connection = sender.switchProtocols(head)
          val socket = WebSocket.server(
            connection,
            head.header(HeaderNames.SecWebSocketProtocol),
            options.copy(autoPong = output.autoPongOnPing)
          )
          run(socket, pipe, output, options)
        }
      },
      webSocket = true
    )
  }

  /** Feeds the received frames into `pipe` and sends what it emits. Closes with 1000 when the pipe completes, with 1011 when it fails, and
    * with 1001 when the thread is interrupted. Returns when the connection fails or the peer breaks the protocol, and `closeTimeout` after
    * the peer closed when the pipe has not completed by then.
    */
  private def run[REQ, RESP](
      socket: WebSocket,
      pipe: Flow[REQ] => Flow[RESP],
      output: WebSocketBodyOutput[?, REQ, RESP, ?, OxStreams],
      options: WebSocketOptions
  ): Unit = {
    try {
      supervised {
        output.autoPing.foreach { case (interval, ping) =>
          forkDiscard {
            closingOnFailure(socket) {
              try {
                forever {
                  sleep(interval)
                  peer(socket.send(ping))
                }
              } catch {
                case _: WebSocketClosed => ()
              }
            }
          }
        }
        val requests = Channel.bufferedDefault[REQ]
        forkDiscard {
          closingOnFailure(socket) {
            new ReceivedFrames(socket, output).foreach(request => requests.send(request))
            requests.done()
          }
          sleep(options.closeTimeout)
          throw WebSocketClosed(None)
        }
        closingOnFailure(socket) {
          pipe(Flow.fromSource(requests)).runForeach(response => peer(socket.send(output.responses.encode(response))))
        }
        peer(socket.send(WebSocketFrame.close))
        timeoutOption(options.closeTimeout)(Flow.fromSource(requests).runDrain()): Unit
      }
    } catch {
      case _: WebSocketClosed | _: PeerFailure => ()
      case e: InterruptedException             =>
        closeWith(socket, GoingAway)
        throw e
    }
  }

  /** Runs `call`, an operation of the WebSocket.
    *
    * @throws PeerFailure
    *   when the connection fails or the peer breaks the protocol
    */
  private[nativeio] def peer[A](call: => A): A = {
    try {
      call
    } catch {
      case e: IOException => throw new PeerFailure(e)
    }
  }

  /** Runs `body`; sends a close frame with 1011 when it fails for another reason than the WebSocket or its peer. */
  private def closingOnFailure(socket: WebSocket)(body: => Unit): Unit = {
    try {
      body
    } catch {
      case e @ (_: WebSocketClosed | _: PeerFailure) => throw e
      case NonFatal(e)                               =>
        closeWith(socket, InternalError)
        throw e
    }
  }

  /** Sends a close frame with `code`, unless the WebSocket is closed already. */
  private def closeWith(socket: WebSocket, code: Int): Unit = {
    try {
      socket.send(WebSocketFrame.Close(code, ""))
    } catch {
      case _: WebSocketClosed | _: IOException => ()
    }
  }
}

/** A failure of a WebSocket's connection or peer, as opposed to one of the pipe. */
private final class PeerFailure(cause: IOException) extends Exception(cause)

/** The requests of a WebSocket, decoded from its frames as the endpoint's `output` says, until either side closes.
  */
private final class ReceivedFrames[REQ](socket: WebSocket, output: WebSocketBodyOutput[?, REQ, ?, ?, OxStreams]) {
  // Fragments of the message being received, when they are concatenated
  private var fragments = Vector.empty[WebSocketFrame.Data[?]]

  /** Passes each request to `f`.
    *
    * @throws WebSocketFrameDecodeFailure
    *   when the endpoint cannot decode a frame
    */
  def foreach(f: REQ => Unit): Unit = {
    Iterator.continually(next()).takeWhile(_.isDefined).flatten.foreach {
      case _: WebSocketFrame.Ping if output.autoPongOnPing                    => ()
      case _: WebSocketFrame.Pong if output.ignorePong                        => ()
      case _: WebSocketFrame.Close if !output.decodeCloseRequests             => ()
      case data: WebSocketFrame.Data[?] if output.concatenateFragmentedFrames =>
        joined(data).foreach(frame => f(decode(frame)))
      case frame => f(decode(frame))
    }
  }

  private def next(): Option[WebSocketFrame] = {
    try {
      Some(TapirWebSocket.peer(socket.receive()))
    } catch {
      case _: WebSocketClosed => None
    }
  }

  /** Returns the whole message once its final fragment arrived. */
  private def joined(data: WebSocketFrame.Data[?]): Option[WebSocketFrame] = {
    fragments :+= data
    if (!data.finalFragment) {
      None
    } else {
      val message = fragments.head match {
        case _: WebSocketFrame.Text =>
          WebSocketFrame.text(fragments.collect { case t: WebSocketFrame.Text => t.payload }.mkString)
        case _: WebSocketFrame.Binary =>
          WebSocketFrame.binary(Array.concat(fragments.collect { case b: WebSocketFrame.Binary => b.payload }*))
      }
      fragments = Vector.empty
      Some(message)
    }
  }

  private def decode(frame: WebSocketFrame): REQ = {
    output.requests.decode(frame) match {
      case DecodeResult.Value(request)   => request
      case failure: DecodeResult.Failure => throw new WebSocketFrameDecodeFailure(frame, failure)
    }
  }
}
