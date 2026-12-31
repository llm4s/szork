package org.llm4s.szork.media

import java.util.concurrent.{CompletableFuture, ConcurrentHashMap}
import org.llm4s.szork.error.CacheError
import org.llm4s.szork.error.ErrorHandling.SzorkResult

/** The media being made now, by key, so that what several callers need at the same time is made, and paid for, once.
  *
  * A key is taken out before its result is given. So `make` should first look for a finished one: it may have been
  * finished since its caller looked.
  */
private[szork] final class InProgress[K, A] {
  private val running = new ConcurrentHashMap[K, CompletableFuture[SzorkResult[A]]]()

  /** The result of what is being made for `key`, a failure too; if nothing is, `make`'s. */
  def share(key: K)(make: => SzorkResult[A]): SzorkResult[A] = {
    val mine = new CompletableFuture[SzorkResult[A]]()
    running.putIfAbsent(key, mine) match {
      case null => run(key, mine)(make)
      case making => making.get()
    }
  }

  /** `make`'s result, whatever else is being made for `key`. Callers of [[share]] wait for this one from now on. */
  def supersede(key: K)(make: => SzorkResult[A]): SzorkResult[A] = {
    val mine = new CompletableFuture[SzorkResult[A]]()
    running.put(key, mine)
    run(key, mine)(make)
  }

  private def run(key: K, mine: CompletableFuture[SzorkResult[A]])(make: => SzorkResult[A]): SzorkResult[A] = {
    var result: SzorkResult[A] = Left(CacheError("What was being made did not finish", None))
    try {
      result = make
      result
    } catch {
      case e: Exception =>
        result = Left(CacheError(s"What was being made failed: ${e.getMessage}", Some(e)))
        throw e
    } finally {
      // Only this one: a newer one may have taken its place
      running.remove(key, mine)
      mine.complete(result)
    }
  }
}
