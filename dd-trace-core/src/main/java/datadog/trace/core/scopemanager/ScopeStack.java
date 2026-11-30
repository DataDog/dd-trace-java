package datadog.trace.core.scopemanager;

import static datadog.trace.core.scopemanager.ContinuableScope.ITERATION;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import java.util.ArrayDeque;

/**
 * The invariant is that the top of a non-empty stack is always active. Anytime a scope is closed,
 * cleanup() is called to ensure the invariant
 */
final class ScopeStack {

  private final ProfilingContextIntegration profilingContextIntegration;
  private final ArrayDeque<ContinuableScope> stack = new ArrayDeque<>(); // previous scopes

  ContinuableScope top; // current scope

  // set by background task when a root iteration scope remains unclosed for too long
  volatile ContinuableScope overdueRootScope;

  // CPA: the task whose active segment is open on this stack, and the task id this stack last
  // sent to the profiler for the thread that runs it. Only touched by that thread.
  private LogicalTask openSegment;
  private long openSegmentStartTicks;
  private long openSegmentSpanId;
  private int profilerTaskId;

  ScopeStack(ProfilingContextIntegration profilingContextIntegration) {
    this.profilingContextIntegration = profilingContextIntegration;
  }

  /** Restore a shallow stack for async propagation purposes. */
  ScopeStack(
      ProfilingContextIntegration profilingContextIntegration,
      ContinuableScope parent,
      ContinuableScope active) {
    this(profilingContextIntegration);
    if (parent != null) {
      stack.push(parent);
    }
    top = active;
  }

  ContinuableScope active() {
    // avoid attaching further spans to the root scope when it's been marked as overdue
    return top != overdueRootScope ? top : null;
  }

  ContinuableScope parent() {
    return stack.peek();
  }

  /** Removes and closes all scopes up to the nearest live scope */
  void cleanup() {
    ContinuableScope curScope = top;
    boolean changedTop = false;
    while (curScope != null && !curScope.alive()) {
      // no longer alive -- trigger listener & null out
      curScope.onProperClose();
      changedTop = true;
      curScope = stack.poll();
    }
    if (curScope != null && curScope == overdueRootScope) {
      // we know this scope is the last on the stack and is overdue
      curScope.onProperClose();
      overdueRootScope = null;
      top = null;
    } else if (changedTop) {
      top = curScope;
      if (curScope != null) {
        curScope.beforeActivated();
        curScope.afterActivated();
      }
    }
    if (LogicalTasks.CONFIGURED && (changedTop || top == null)) {
      syncLogicalTask();
    }
    if (top == null) {
      onBecomeEmpty();
    }
  }

  /** Marks a new scope as current, pushing the previous onto the stack */
  void push(final ContinuableScope scope) {
    scope.beforeActivated();
    if (top != null) {
      stack.push(top);
    } else {
      onBecomeNonEmpty();
    }
    top = scope;
    scope.afterActivated();
    if (LogicalTasks.CONFIGURED) {
      syncLogicalTask();
    }
  }

  /** Fast check to see if the expectedScope is on top */
  boolean checkTop(final ContinuableScope expectedScope) {
    return expectedScope.equals(top);
  }

  /**
   * Slower check to see if overdue scopes ahead of the expected scope are all ITERATION scopes.
   * These represent iterations that are now out-of-scope and can be finished ready for cleanup.
   */
  final boolean checkOverdueScopes(final ContinuableScope expectedScope) {
    // we already know 'top' isn't the expected scope, so just need to check its source
    if (top == null || top.source() != ITERATION) {
      return false;
    }
    // avoid calling close() as we're already in that method, instead just clear any
    // remaining references so the scope gets removed in the subsequent cleanup() call
    top.clearReferences();
    AgentSpan span = top.span();
    if (span != null) {
      span.finishWithEndToEnd();
    }
    // now do the same for any previous iteration scopes ahead of the expected scope
    for (ContinuableScope scope : stack) {
      if (scope.source() != ITERATION) {
        return expectedScope.equals(scope);
      } else {
        scope.clearReferences();
        span = scope.span();
        if (span != null) {
          span.finishWithEndToEnd();
        }
      }
    }
    return false; // we didn't find the expected scope
  }

  /** Returns the current depth, including the top scope */
  int depth() {
    return top != null ? 1 + stack.size() : 0;
  }

  // DQH - regrettably needed for pre-existing tests
  void clear() {
    stack.clear();
    top = null;
  }

  /**
   * Makes the CPA segment and profiler task id follow the top scope: a task pushed over another (a
   * stolen fork-join task, a nested callback) ends the outer segment, which restarts on pop.
   */
  void syncLogicalTask() {
    // unsampled fast path; a segment or task id left from a finished trace still gets closed
    if (openSegment == null && profilerTaskId == 0 && !LogicalTasks.hasLiveTraces()) {
      return;
    }
    LogicalTasks engine = LogicalTasks.active();
    if (engine == null) {
      return;
    }
    ContinuableScope scope = top;
    LogicalTask task = scope != null ? LogicalTasks.taskOf(scope.context) : null;
    LogicalTask segment;
    if (task != null && task.isInline()) {
      // an inline task (stream subtask, relay, dispatch) has no segment: the open one continues
      segment = openSegment;
    } else {
      segment = task != null && task.ownsSegments() ? task : null;
    }
    if (segment != openSegment) {
      long now = engine.currentTicks();
      endOpenSegment(now);
      openSegment = segment;
      openSegmentStartTicks = now;
      openSegmentSpanId = 0;
      if (segment != null) {
        AgentSpan span = scope.span();
        openSegmentSpanId = span != null ? span.getSpanId() : 0;
        segment.claimPool(LogicalTasks.poolIdOf(Thread.currentThread()));
      }
    }
    int taskId = task != null ? task.id() : 0;
    // set while sampled even when unchanged: clearing the profiler context may reset it
    if (taskId != 0 || profilerTaskId != 0) {
      engine.setCurrentTaskId(taskId);
      profilerTaskId = taskId;
    }
  }

  /**
   * Called on the thread that swaps {@code previous} out for this stack: closes the segment open on
   * {@code previous} (a virtual thread unmounting ends its segment) and syncs this stack's top.
   */
  void takeOverLogicalTask(ScopeStack previous) {
    LogicalTasks engine = LogicalTasks.active();
    if (engine == null) {
      return;
    }
    previous.endOpenSegment(engine.currentTicks());
    profilerTaskId = previous.profilerTaskId;
    previous.profilerTaskId = 0;
    syncLogicalTask();
  }

  /** Called on a virtual thread about to unmount: ends its segment and clears the carrier's id. */
  void suspendLogicalTask() {
    LogicalTasks engine = LogicalTasks.active();
    if (engine == null) {
      return;
    }
    endOpenSegment(engine.currentTicks());
    if (profilerTaskId != 0) {
      engine.setCurrentTaskId(0);
      profilerTaskId = 0;
    }
  }

  private void endOpenSegment(long endTicks) {
    if (openSegment != null) {
      openSegment.emitSegment(openSegmentSpanId, openSegmentStartTicks, endTicks);
      openSegment = null;
    }
  }

  /** Notifies profiler that this thread has a context now */
  private void onBecomeNonEmpty() {
    try {
      profilingContextIntegration.onAttach();
    } catch (Throwable e) {
      ContinuableScopeManager.ratelimitedLog.warn("Unexpected profiling exception", e);
    }
  }

  /** Notifies profiler that this thread no longer has a context */
  private void onBecomeEmpty() {
    try {
      profilingContextIntegration.onDetach();
    } catch (Throwable e) {
      ContinuableScopeManager.ratelimitedLog.warn("Unexpected profiling exception", e);
    }
  }
}
