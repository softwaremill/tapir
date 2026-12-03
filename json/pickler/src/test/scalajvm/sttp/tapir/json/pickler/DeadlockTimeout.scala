package sttp.tapir.json.pickler

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}

/** Runs `body`, failing instead of hanging if it deadlocks. */
object DeadlockTimeout {
  def apply[T](body: => T): T = Await.result(Future(body), 10.seconds)
}
