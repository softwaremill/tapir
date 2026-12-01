package sttp.tapir.json.pickler

/** Scala.js is single-threaded, so `body` can't deadlock. */
object DeadlockTimeout {
  def apply[T](body: => T): T = body
}
