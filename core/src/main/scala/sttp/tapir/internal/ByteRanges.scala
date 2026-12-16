package sttp.tapir.internal

import sttp.model.headers.Range
import sttp.tapir.RangeValue

private[tapir] object ByteRanges {

  /** Resolves a requested byte range against the content size, as described in RFC 9110 §14.1.2.
    *
    * @return
    *   `None` if the range is not satisfiable; otherwise a range with both `start` and `end` set, where `0 <= start <= end < contentSize`.
    */
  def resolve(range: Range, contentSize: Long): Option[RangeValue] = {
    val last = contentSize - 1
    (range.start, range.end) match {
      case (Some(start), end) if start < contentSize && end.forall(start <= _) =>
        Some(RangeValue(Some(start), Some(end.fold(last)(math.min(_, last))), contentSize))
      // a suffix range: `end` is the suffix length; an empty content has no bytes to return
      case (None, Some(suffixLength)) if suffixLength > 0 && contentSize > 0 =>
        Some(RangeValue(Some(math.max(0L, contentSize - suffixLength)), Some(last), contentSize))
      case _ => None
    }
  }
}
