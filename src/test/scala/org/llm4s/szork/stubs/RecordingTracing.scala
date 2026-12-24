package org.llm4s.szork.stubs

import org.llm4s.error.LLMError
import org.llm4s.trace.{NoOpTracing, TraceEvent}
import scala.collection.mutable.ListBuffer

/** A tracer that keeps every event it is given, in the order they arrive. */
class RecordingTracing extends NoOpTracing {
  val events: ListBuffer[TraceEvent] = ListBuffer.empty

  override def traceEvent(event: TraceEvent): Either[LLMError, Unit] = {
    events += event
    Right(())
  }
}
