package datadog.trace.instrumentation.grpc.client;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import net.bytebuddy.asm.Advice;

/**
 * CPA only: a client call parses each response message once, in its delivery, which runs in the
 * call's task. Each parse uses up one message of the demand the consumer requested.
 */
public final class MethodDescriptorInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return "io.grpc.MethodDescriptor";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    if (LogicalTasks.CONFIGURED) {
      transformer.applyAdvice(
          named("parseResponse").and(isMethod()).and(takesArguments(1)),
          getClass().getName() + "$Delivered");
    }
  }

  public static final class Delivered {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void after() {
      if (LogicalTasks.mayRunSampledTask()) {
        LogicalTask task = LogicalTasks.currentTask();
        if (task != null) {
          task.onRemoteMessageDelivered();
        }
      }
    }
  }
}
