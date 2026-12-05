package datadog.trace.instrumentation.kafka_clients38;

import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import net.bytebuddy.asm.Advice;

/**
 * A consumer {@code poll}: while the thread waits for records, its task's CPA segment ends and the
 * thread is not counted as active, so the wait is not the task's own work.
 */
public class ConsumerPollWaitAdvice {

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static Object enter() {
    return LogicalTasks.CONFIGURED ? LogicalTasks.enterWait() : null;
  }

  @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
  public static void exit(@Advice.Enter final Object wait) {
    if (wait != null) {
      LogicalTasks.exitWait(wait);
      if (wait instanceof LogicalTask) {
        LogicalTasks.endWait((LogicalTask) wait);
      }
    }
  }
}
