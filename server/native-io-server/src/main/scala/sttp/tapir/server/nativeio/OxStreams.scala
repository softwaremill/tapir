package sttp.tapir.server.nativeio

import ox.Chunk
import ox.flow.Flow
import sttp.capabilities.Streams

/** The streaming capability of endpoints whose bodies are Ox flows of byte chunks. */
trait OxStreams extends Streams[OxStreams] {
  override type BinaryStream = Flow[Chunk[Byte]]
  override type Pipe[A, B] = Flow[A] => Flow[B]
}

/** The streaming capability of endpoints whose bodies are Ox flows of byte chunks. */
object OxStreams extends OxStreams
