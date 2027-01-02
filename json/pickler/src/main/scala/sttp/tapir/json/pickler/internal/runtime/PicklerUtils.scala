package sttp.tapir.json.pickler.internal.runtime

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonValueCodec, ReaderConfig, WriterConfig}
import sttp.tapir.Codec.JsonCodec
import sttp.tapir.Schema
import sttp.tapir.json.jsoniter.TapirJsonJsoniter
import sttp.tapir.json.pickler.Pickler

/** Runtime helpers invoked by macro-generated code, plus the bridge from a jsoniter-scala codec to a tapir codec.
  *
  * Everything here must be public (the generated code lives in user compilation units) and must not depend on any macro machinery.
  */
object PicklerUtils {

  def toTapirCodec[A](codec: JsonValueCodec[A], schema: Schema[A], readerConfig: ReaderConfig, writerConfig: WriterConfig): JsonCodec[A] =
    TapirJsonJsoniter.jsonCodec(
      if (readerConfig eq Pickler.defaultReaderConfig) codec else CodecCombinators.decodingNestedWith(readerConfig, codec),
      schema,
      readerConfig,
      writerConfig
    )
}
