package datadog.trace.instrumentation.kafka_clients38;

import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import net.bytebuddy.asm.Advice;
import org.apache.kafka.clients.producer.internals.FutureRecordMetadata;

/**
 * A blocking {@code FutureRecordMetadata.get}: the waiting task's CPA segment ends while the thread
 * blocks, and the producer's bounded call (stored by {@link ProducerAdvice}) completes it at the
 * wake, so the wait is the broker's time and not the task's own. A send that no call stands for
 * links the waiter from 0: the future was completed outside the trace.
 */
public class ProducerFutureWaitAdvice {

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static Object enter(@Advice.This final FutureRecordMetadata future) {
    // a done future returns without blocking
    return LogicalTasks.CONFIGURED && !future.isDone() ? LogicalTasks.enterWait() : null;
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void exit(
      @Advice.This final FutureRecordMetadata future, @Advice.Enter final Object wait) {
    if (wait == null) {
      return;
    }
    LogicalTasks.exitWait(wait);
    if (wait instanceof LogicalTask) {
      LogicalTask waiting = (LogicalTask) wait;
      if (future.isDone()) {
        LogicalTask call =
            InstrumentationContext.get(FutureRecordMetadata.class, LogicalTask.class).get(future);
        if (call != null) {
          LogicalTasks.completeWaitOnCall(call, waiting);
        } else {
          // no call of a sampled trace sent it: the completer is not a task of this trace
          LogicalTasks.completeFromOutside(waiting);
        }
      }
      LogicalTasks.endWait(waiting);
    }
  }
}
