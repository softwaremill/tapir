package sttp.tapir.server.nativeio.internal

import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

import sttp.shared.Identity
import sttp.tapir.server.interpreter.BodyListener

import net.reactivecore.nativeio.Connection
import net.reactivecore.nativeio.http.{BodyWriter, ResponseHead}
import net.reactivecore.nativeio.http.server.ResponseSender

/** Tells tapir when a [[ResponseBody]] is written, or a WebSocket opened. */
private[nativeio] object TapirBodyListener extends BodyListener[Identity, ResponseBody] {

  def onComplete(body: ResponseBody)(callback: Try[Unit] => Unit): ResponseBody = {
    if (body.webSocket) {
      body.copy(send = (head, sender) => body.send(head, new HandshakeReporter(sender, callback)))
    } else {
      body.copy(send = (head, sender) => {
        reportingFailure(callback)(body.send(head, sender))
        callback(Success(()))
      })
    }
  }

  /** Runs `action`; reports any failure, an interruption included, to `callback` and rethrows it. */
  private def reportingFailure[A](callback: Try[Unit] => Unit)(action: => A): A = {
    try {
      action
    } catch {
      case e: Throwable =>
        try {
          callback(Failure(e))
        } catch {
          case NonFatal(other) => e.addSuppressed(other)
        }
        throw e
    }
  }

  /** Passes the answer to a WebSocket handshake on to `sender`; reports to `callback` once a refusal is sent or the protocol switched.
    */
  private final class HandshakeReporter(sender: ResponseSender, callback: Try[Unit] => Unit) extends ResponseSender {
    def write(head: ResponseHead, body: Array[Byte]): Unit = {
      reportingFailure(callback)(sender.write(head, body))
      callback(Success(()))
    }

    def start(head: ResponseHead): BodyWriter = sender.start(head)

    def switchProtocols(head: ResponseHead): Connection = {
      val connection = reportingFailure(callback)(sender.switchProtocols(head))
      callback(Success(()))
      connection
    }
  }
}
