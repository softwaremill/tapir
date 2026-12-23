package sttp.tapir.server.nativeio

import sttp.shared.Identity
import sttp.tapir.{Defaults, TapirFile}
import sttp.tapir.model.ServerRequest
import sttp.tapir.server.interceptor.{CustomiseInterceptors, Interceptor}
import sttp.tapir.server.interceptor.log.DefaultServerLog

import net.reactivecore.nativeio.http.websocket.WebSocketOptions

/** Configures how a [[NativeIoSyncServerInterpreter]] answers requests.
  *
  * @param interceptors
  *   tapir's interceptors, such as logging, error handling, metrics and CORS; the first one runs first
  * @param createFile
  *   creates the file that a file body or file part of a request is written to
  * @param deleteFile
  *   deletes such a file once its request is answered, or when writing it fails
  * @param webSocket
  *   the limits and timeouts of WebSockets; an endpoint's `autoPongOnPing` replaces `autoPong`
  */
final case class NativeIoSyncServerOptions(
    interceptors: List[Interceptor[Identity]],
    createFile: ServerRequest => TapirFile = _ => Defaults.createTempFile(),
    deleteFile: TapirFile => Unit = Defaults.deleteFile(),
    webSocket: WebSocketOptions = WebSocketOptions()
) {

  /** Returns these options with `interceptor` running before the others. */
  def prependInterceptor(interceptor: Interceptor[Identity]): NativeIoSyncServerOptions = {
    copy(interceptors = interceptor :: interceptors)
  }

  /** Returns these options with `interceptor` running after the others. */
  def appendInterceptor(interceptor: Interceptor[Identity]): NativeIoSyncServerOptions = {
    copy(interceptors = interceptors :+ interceptor)
  }
}

/** Default options and tapir's builder for [[NativeIoSyncServerOptions]]. */
object NativeIoSyncServerOptions {

  /** Prints exceptions of the server logic to stderr and logs nothing else. */
  val defaultServerLog: DefaultServerLog[Identity] = DefaultServerLog[Identity](
    doLogWhenReceived = _ => (),
    doLogWhenHandled = (_, _) => (),
    doLogAllDecodeFailures = (_, _) => (),
    doLogExceptions = (message, failure) => {
      System.err.println(message)
      failure.printStackTrace()
    },
    noLog = ()
  )

  /** Returns tapir's builder of interceptors, starting from the defaults with [[defaultServerLog]]. */
  def customiseInterceptors: CustomiseInterceptors[Identity, NativeIoSyncServerOptions] = {
    CustomiseInterceptors[Identity, NativeIoSyncServerOptions](createOptions = customised => {
      NativeIoSyncServerOptions(customised.interceptors)
    }).serverLog(defaultServerLog)
  }

  /** tapir's default interceptors, with [[defaultServerLog]]. */
  val default: NativeIoSyncServerOptions = customiseInterceptors.options
}
