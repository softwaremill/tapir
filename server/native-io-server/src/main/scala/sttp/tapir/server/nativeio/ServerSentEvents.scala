package sttp.tapir.server.nativeio

import java.nio.charset.StandardCharsets

import ox.Chunk
import ox.flow.Flow
import sttp.model.sse.ServerSentEvent
import sttp.tapir.{CodecFormat, StreamBodyIO, streamTextBody}

/** A `text/event-stream` body of server-sent events, sent to the client as each event is emitted. */
val serverSentEventsBody: StreamBodyIO[Flow[Chunk[Byte]], Flow[ServerSentEvent], OxStreams] = {
  streamTextBody(OxStreams)(CodecFormat.TextEventStream(), Some(StandardCharsets.UTF_8))
    .map(ServerSentEvents.parse)(ServerSentEvents.serialize)
}

/** Conversion of server-sent events from and to bytes. */
private[nativeio] object ServerSentEvents {

  /** Returns the bytes of `events`, each followed by an empty line. */
  def serialize(events: Flow[ServerSentEvent]): Flow[Chunk[Byte]] = {
    events.map(event => Chunk.fromArray(s"$event\n\n".getBytes(StandardCharsets.UTF_8)))
  }

  /** Returns the events in `bytes`, which are separated by empty lines ending in LF or CRLF. */
  def parse(bytes: Flow[Chunk[Byte]]): Flow[ServerSentEvent] = {
    bytes.linesUtf8
      .map(_.stripSuffix("\r"))
      .mapStatefulConcat(Vector.empty[String])((lines, line) => {
        if (line.isEmpty) (Vector.empty, List(lines)) else (lines :+ line, Nil)
      })
      .filter(_.nonEmpty)
      .map(lines => ServerSentEvent.parse(lines.toList))
  }
}
