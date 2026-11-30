package sttp.tapir.server.netty.sync.internal

import _root_.ox.Chunk
import _root_.ox.flow.Flow
import _root_.ox.flow.reactive.FlowReactiveStreams
import io.netty.handler.codec.http.HttpContent
import io.netty.handler.codec.http.multipart.{HttpPostMultipartRequestDecoder, InterfaceHttpData}
import org.playframework.netty.http.StreamedHttpRequest
import org.reactivestreams.Publisher
import ox.channels.ChannelClosedException
import sttp.capabilities.StreamMaxLengthExceededException
import sttp.monad.{IdentityMonad, MonadError}
import sttp.shared.Identity
import sttp.tapir.{RawBodyType, RawPart, TapirFile}
import sttp.tapir.model.ServerRequest
import sttp.tapir.server.interpreter.RawValue
import sttp.tapir.server.netty.internal.NettyRequestBody
import sttp.tapir.server.netty.internal.reactivestreams.{CopyingPublisher, FileWriterSubscriber, SimpleSubscriber}
import sttp.tapir.server.netty.sync.*

import java.nio.file.Files

private[sync] class NettySyncRequestBody(
    val createFile: ServerRequest => TapirFile,
    val deleteFile: TapirFile => Unit,
    val multipartTempDirectory: Option[TapirFile],
    val multipartMinSizeForDisk: Option[Long]
) extends NettyRequestBody[Identity, OxStreams]:

  override given monad: MonadError[Identity] = IdentityMonad
  override val streams: OxStreams = OxStreams

  override def publisherToBytes(publisher: Publisher[HttpContent], contentLength: Option[Long], maxBytes: Option[Long]): Array[Byte] =
    SimpleSubscriber.processAllBlocking(publisher, contentLength, maxBytes)

  override def publisherToMultipart(
      nettyRequest: StreamedHttpRequest,
      serverRequest: ServerRequest,
      m: RawBodyType.MultipartBody,
      maxBytes: Option[Long]
  ): RawValue[Seq[RawPart]] = {
    val decoder = new HttpPostMultipartRequestDecoder(httpDataFactory, nettyRequest)

    val rawParts =
      try
        val requestFlow = FlowReactiveStreams.fromPublisher(nettyRequest, _.release(): Unit)
        (maxBytes match
          case Some(value) =>
            requestFlow.mapStatefulConcat(0): (bytesSoFar, httpContent) =>
              val newBytesSoFar = bytesSoFar + httpContent.content().readableBytes()
              if (newBytesSoFar > value) then
                // ox already emitted this chunk, so it won't release it, and the decoder never gets it
                val _ = httpContent.release()
                throw StreamMaxLengthExceededException(value)
              (newBytesSoFar, decoder.decodeChunk(httpContent))
          case None => requestFlow.mapConcat(httpContent => decoder.decodeChunk(httpContent))
        ).mapConcat: httpData =>
          m.partType(httpData.getName).map(partType => toRawPart(serverRequest, httpData, partType))
        .runToList()
      catch
        case t: Throwable =>
          decoder.destroy()
          throw (t match
            case ChannelClosedException.Error(cause) => cause
            case _                                   => t
          )

    RawValue.fromParts(rawParts).copy(cleanup = Some(() => decoder.destroy()))
  }

  override def writeToFile(serverRequest: ServerRequest, file: TapirFile, maxBytes: Option[Long]): Unit =
    try
      serverRequest.underlying match
        case r: StreamedHttpRequest => FileWriterSubscriber.processAllBlocking(r, file.toPath, maxBytes)
        case _                      => ()     // Empty request
    catch
      case e =>
        deleteFile(file)
        throw e

  override def writeBytesToFile(bytes: Array[Byte], file: TapirFile): Unit = Files.write(file.toPath, bytes): Unit

  override def toStream(serverRequest: ServerRequest, maxBytes: Option[Long]): Flow[Chunk[Byte]] =
    serverRequest.underlying match
      case r: StreamedHttpRequest =>
        markBodyReadLazily(serverRequest)
        val rawChunkFlow = FlowReactiveStreams.fromPublisher(new CopyingPublisher(r)).map(Chunk.fromArray)

        maxBytes match
          case Some(max) =>
            rawChunkFlow.mapStateful(0): (bytesSoFar, chunk) =>
              val newBytesSoFar = bytesSoFar + chunk.size
              if (newBytesSoFar > max) then throw StreamMaxLengthExceededException(max)
              (newBytesSoFar, chunk)
          case None => rawChunkFlow

      case _ => Flow.empty // Empty request, return an empty stream

extension (decoder: HttpPostMultipartRequestDecoder)
  private def decodeChunk(httpContent: HttpContent): Seq[InterfaceHttpData] =
    try
      // offer() copies the readable bytes into the decoder's own buffer (released later via decoder.destroy()),
      // and does not retain the passed content - so we must release the incoming chunk here to avoid a ByteBuf leak
      decoder.offer(httpContent)
      Iterator.continually(maybeNext()).takeWhile(_.nonEmpty).flatten.toSeq
    finally
      val _ = httpContent.release()

  private def maybeNext(): Option[InterfaceHttpData] = Option.when(decoder.hasNext)(decoder.next())
