package datadog.trace.core.scopemanager;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;

/**
 * Continuation of a CPA-sampled trace. It carries the child task that the resumed work runs and
 * activates the captured context with that task, or the task it adopted, added under {@link
 * LogicalTask#CONTEXT_KEY}.
 */
final class LogicalScopeContinuation extends ScopeContinuation implements LogicalTask.Holder {
  private final LogicalTask task;

  // resumed contexts are equal across activations; racing resumes may each build one
  private volatile Context taskContext;
  private volatile Context dispatchContext;

  LogicalScopeContinuation(
      final ContinuableScopeManager scopeManager,
      final Context context,
      final byte source,
      final AgentTraceCollector traceCollector,
      final LogicalTask task) {
    super(scopeManager, context, source, traceCollector);
    this.task = task;
  }

  @Override
  public LogicalTask logicalTask() {
    return task;
  }

  @Override
  public Context taskContext() {
    return activationContext();
  }

  @Override
  public ContextScope resumeForDispatch() {
    Context dispatch = dispatchContext;
    if (dispatch == null) {
      dispatch = context.with(LogicalTask.CONTEXT_KEY, task.dispatchView());
      dispatchContext = dispatch;
    }
    return resume(dispatch);
  }

  @Override
  Context activationContext() {
    Context resumed = taskContext;
    if (resumed == null) {
      // a task no call site described is named after the span it continues
      AgentSpan span = AgentSpan.fromContext(context);
      CharSequence operation = span != null ? span.getOperationName() : null;
      task.resolve(operation != null ? operation.toString() : "");
      resumed = context.with(LogicalTask.CONTEXT_KEY, task.target());
      taskContext = resumed;
    }
    return resumed;
  }
}
