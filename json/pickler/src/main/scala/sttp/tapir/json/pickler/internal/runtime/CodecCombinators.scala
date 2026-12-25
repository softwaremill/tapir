package sttp.tapir.json.pickler.internal.runtime

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromArrayReentrant, JsonReader, JsonValueCodec, JsonWriter, ReaderConfig}
import sttp.tapir.json.pickler.Pickler

import scala.collection.Factory
import scala.reflect.ClassTag
import scala.util.control.NonFatal

/** Hand-written `JsonValueCodec` combinators, for the shapes `JsonCodecMaker` either cannot produce or cannot produce from a codec that
  * already exists at runtime.
  *
  * Two kinds of callers:
  *   - the `Pickler` facade (`asOption`, `asIterable`, `asArray`, `picklerForMap`, `derivedEnumeration`), which wraps a codec it already
  *     holds — `JsonCodecMaker.make` cannot help there because it runs at compile time;
  *   - the derivation macro, for `Either`, which jsoniter has no encoding for.
  *
  * Token handling follows the code `JsonCodecMaker` generates for the same shapes, so that the JSON accepted and produced here is
  * indistinguishable from jsoniter's own.
  */
object CodecCombinators {

  /** `None` is `null`; anything else is the inner value. Matches jsoniter's handling of a standalone `Option`. */
  def option[T](inner: JsonValueCodec[T]): JsonValueCodec[Option[T]] = new JsonValueCodec[Option[T]] {
    def nullValue: Option[T] = None
    def decodeValue(in: JsonReader, default: Option[T]): Option[T] =
      if (in.isNextToken('n')) in.readNullOrError(default, "expected value or null")
      else {
        in.rollbackToken()
        Some(inner.decodeValue(in, inner.nullValue))
      }
    def encodeValue(x: Option[T], out: JsonWriter): Unit = x match {
      case Some(v) => inner.encodeValue(v, out)
      case None    => out.writeNull()
    }
  }

  def iterable[T, C[X] <: Iterable[X]](inner: JsonValueCodec[T])(implicit factory: Factory[T, C[T]]): JsonValueCodec[C[T]] =
    new JsonValueCodec[C[T]] {
      // `nullValue` is requested for every element decoded by an enclosing codec, so it must not allocate each time.
      private val empty: C[T] = factory.newBuilder.result()
      def nullValue: C[T] = empty
      def decodeValue(in: JsonReader, default: C[T]): C[T] =
        readArray(in, default, factory.newBuilder, inner)
      def encodeValue(x: C[T], out: JsonWriter): Unit = writeArray(x, out, inner)
    }

  def array[T: ClassTag](inner: JsonValueCodec[T]): JsonValueCodec[Array[T]] = new JsonValueCodec[Array[T]] {
    private val empty: Array[T] = Array.empty[T]
    def nullValue: Array[T] = empty
    def decodeValue(in: JsonReader, default: Array[T]): Array[T] = readArray(in, default, Array.newBuilder[T], inner)
    def encodeValue(x: Array[T], out: JsonWriter): Unit = {
      out.writeArrayStart()
      var i = 0
      while (i < x.length) {
        inner.encodeValue(x(i), out)
        i += 1
      }
      out.writeArrayEnd()
    }
  }

  /** Keys go through `keyToString` / `stringToKey`, values through their codec — the same two functions the schema side
    * (`Schema.schemaForMap(keyToString)`) documents.
    */
  def map[K, V](keyToString: K => String, stringToKey: String => K, values: JsonValueCodec[V]): JsonValueCodec[Map[K, V]] =
    new JsonValueCodec[Map[K, V]] {
      def nullValue: Map[K, V] = Map.empty
      def decodeValue(in: JsonReader, default: Map[K, V]): Map[K, V] =
        if (in.isNextToken('{')) {
          if (in.isNextToken('}')) Map.empty
          else {
            in.rollbackToken()
            val builder = Map.newBuilder[K, V]
            while ({
              val rawKey = in.readKeyAsString()
              // A failing key parser is a malformed document, reported with jsoniter's position information like any
              // other decoding error (and hence as a `JsonReaderException`, which `toTapirCodec` turns into a
              // `JsonDecodeException` with a message).
              val key =
                try stringToKey(rawKey)
                catch {
                  case NonFatal(e) => in.decodeError(s"illegal map key '$rawKey': ${Option(e.getMessage).getOrElse(e.getClass.getName)}")
                }
              builder += key -> values.decodeValue(in, values.nullValue)
              in.isNextToken(',')
            }) ()
            if (in.isCurrentToken('}')) builder.result() else in.objectEndOrCommaError()
          }
        } else in.readNullOrTokenError(default, '{')
      def encodeValue(x: Map[K, V], out: JsonWriter): Unit = {
        out.writeObjectStart()
        x.foreach { case (k, v) =>
          out.writeKey(keyToString(k))
          values.encodeValue(v, out)
        }
        out.writeObjectEnd()
      }
    }

  // jsoniter gives a codec no access to the configuration of the reader it decodes from, while `either` has to start readers of its own.
  // Thread-local, since the decoding of one value runs on one thread.
  private val nestedReaderConfig = new ThreadLocal[ReaderConfig]

  /** `codec`, whose nested readers (those of [[either]]) use `config`. */
  def decodingNestedWith[T](config: ReaderConfig, codec: JsonValueCodec[T]): JsonValueCodec[T] = new JsonValueCodec[T] {
    def nullValue: T = codec.nullValue
    def decodeValue(in: JsonReader, default: T): T = {
      val previous = nestedReaderConfig.get()
      nestedReaderConfig.set(config)
      try codec.decodeValue(in, default)
      finally nestedReaderConfig.set(previous)
    }
    def encodeValue(x: T, out: JsonWriter): Unit = codec.encodeValue(x, out)
  }

  /** Untagged: a `Left` is written as the bare left value, a `Right` as the bare right value. Decoding tries the right codec first and
    * falls back to the left one — the convention of tapir core's `Codec.eitherRight`, and the only encoding that agrees with core's
    * `Schema.schemaForEither` (a coproduct with no discriminator).
    *
    * The value is read as raw bytes and re-parsed rather than decoded with `setMark`/`rollbackToMark`, because jsoniter does not allow
    * marks to nest and a generated coproduct codec uses one itself (`requireDiscriminatorFirst(false)`).
    *
    * The value is re-read with the `ReaderConfig` of the enclosing decoding when it was set with [[decodingNestedWith]] (as the tapir
    * codecs of picklers do), with `Pickler.defaultReaderConfig` otherwise.
    *
    * Any non-fatal failure of the right codec (not only a `JsonReaderException`: a user codec may throw anything) falls back to the left
    * one. If both fail, the *right* failure is reported, since `Right` is the side the encoding is expected to be.
    */
  def either[A, B](left: JsonValueCodec[A], right: JsonValueCodec[B]): JsonValueCodec[Either[A, B]] =
    new JsonValueCodec[Either[A, B]] {
      def nullValue: Either[A, B] = null
      def decodeValue(in: JsonReader, default: Either[A, B]): Either[A, B] = {
        val raw = in.readRawValAsBytes()
        val config = Option(nestedReaderConfig.get()).getOrElse(Pickler.defaultReaderConfig)
        try Right(readFromArrayReentrant(raw, config)(using right))
        catch {
          case NonFatal(rightFailure) =>
            try Left(readFromArrayReentrant(raw, config)(using left))
            catch { case NonFatal(_) => throw rightFailure }
        }
      }
      def encodeValue(x: Either[A, B], out: JsonWriter): Unit = x match {
        case Left(a)  => left.encodeValue(a, out)
        case Right(b) => right.encodeValue(b, out)
      }
    }

  /** A singleton on its own, as an object without fields: what its schema (an `SProduct` without fields) documents. The fields of a read
    * object are skipped, as jsoniter does for unknown fields.
    */
  def singleton[T](value: T): JsonValueCodec[T] = new JsonValueCodec[T] {
    def nullValue: T = null.asInstanceOf[T]
    def decodeValue(in: JsonReader, default: T): T =
      if (in.isNextToken('{')) {
        in.rollbackToken()
        in.skip()
        value
      } else in.readNullOrTokenError(default, '{')
    def encodeValue(x: T, out: JsonWriter): Unit = {
      out.writeObjectStart()
      out.writeObjectEnd()
    }
  }

  /** Whether every value is `None`: the `Option` defaults of a case class, which decide how its `None`s are written. */
  def allNone(defaults: List[Any]): Boolean = defaults.forall(_ == None)

  /** `value -> encode(value)` for every value, failing if two values share an encoding. */
  private def injective[T, E](values: List[T], encode: T => E): (Map[T, E], Map[E, T]) = {
    val encoded: Map[T, E] = values.map(v => v -> encode(v)).toMap
    val decoded: Map[E, T] = encoded.map(_.swap)
    if (decoded.size != encoded.size) {
      val duplicates = encoded.groupMap(_._2)(_._1).collect { case (e, vs) if vs.size > 1 => s"'$e' <- ${vs.mkString(", ")}" }
      throw new IllegalArgumentException(
        s"Enumeration encoding is not injective, several values share an encoding: ${duplicates.mkString("; ")}"
      )
    }
    (encoded, decoded)
  }

  /** A number per value, chosen by `encode`; decoding uses the reverse mapping, built once. */
  def intEnum[T](values: List[T], encode: T => Int): JsonValueCodec[T] = {
    val (encoded, decoded) = injective(values, encode)
    new JsonValueCodec[T] {
      def nullValue: T = null.asInstanceOf[T]
      def decodeValue(in: JsonReader, default: T): T = {
        val i = in.readInt()
        decoded.getOrElse(i, in.decodeError(s"illegal enum value $i"))
      }
      def encodeValue(x: T, out: JsonWriter): Unit = out.writeVal(encoded(x))
    }
  }

  /** A bare string per value, chosen by `encode`; decoding uses the reverse mapping, built once. */
  def stringEnum[T](values: List[T], encode: T => String): JsonValueCodec[T] = {
    val (encoded, decoded) = injective(values, encode)
    new JsonValueCodec[T] {
      def nullValue: T = null.asInstanceOf[T]
      def decodeValue(in: JsonReader, default: T): T = {
        val s = in.readString(null)
        if (s eq null) default
        else decoded.getOrElse(s, in.enumValueError(s))
      }
      def encodeValue(x: T, out: JsonWriter): Unit = out.writeVal(encoded(x))
    }
  }

  // -- shared token handling, mirroring JsonCodecMaker's generated code for collections --------------------------

  private def readArray[T, C](
      in: JsonReader,
      default: C,
      builder: scala.collection.mutable.Builder[T, C],
      inner: JsonValueCodec[T]
  ): C =
    if (in.isNextToken('[')) {
      if (in.isNextToken(']')) builder.result()
      else {
        in.rollbackToken()
        while ({
          builder += inner.decodeValue(in, inner.nullValue)
          in.isNextToken(',')
        }) ()
        if (in.isCurrentToken(']')) builder.result() else in.arrayEndOrCommaError()
      }
    } else in.readNullOrTokenError(default, '[')

  private def writeArray[T](xs: Iterable[T], out: JsonWriter, inner: JsonValueCodec[T]): Unit = {
    out.writeArrayStart()
    xs.foreach(inner.encodeValue(_, out))
    out.writeArrayEnd()
  }
}
