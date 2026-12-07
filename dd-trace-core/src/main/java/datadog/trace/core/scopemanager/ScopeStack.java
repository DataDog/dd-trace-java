package datadog.trace.core.scopemanager;

import static datadog.trace.core.scopemanager.ContinuableScope.ITERATION;

import datadog.context.Context;
import datadog.environment.ThreadSupport;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.bootstrap.instrumentation.api.LogicalTraceState;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.ArrayDeque;
import java.util.Iterator;
import javax.annotation.Nullable;

/**
 * The invariant is that the top of a non-empty stack is always active. Anytime a scope is closed,
 * cleanup() is called to ensure the invariant
 */
@SuppressFBWarnings(
    value = {"AT_STALE_THREAD_WRITE_OF_PRIMITIVE", "AT_NONATOMIC_64BIT_PRIMITIVE"},
    justification = "The CPA segment fields are only touched by the thread that owns this stack")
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
  // the open segment is the root credited by fallback: see LogicalTasks.isRootFallback
  private boolean openSegmentRootFallback;
  private int profilerTaskId;
  // the task blocked in a future wait on this stack: its segment stays closed until the wait ends
  private LogicalTask waitingTask;
  // the LogicalTasks.mayRunSampledTask slot this stack counts in while its top runs a sampled task
  private int sampledSlot = -1;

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
    if (LogicalTasks.CONFIGURED) {
      trackSampledSlot(-1);
    }
  }

  /**
   * Makes the CPA segment and profiler task id follow the top scope: a task pushed over another (a
   * stolen fork-join task, a nested callback) ends the outer segment, which restarts on pop.
   */
  void syncLogicalTask() {
    // unsampled fast path; a segment or task id left from a finished trace still gets closed
    if (openSegment == null
        && profilerTaskId == 0
        && sampledSlot < 0
        && !LogicalTasks.hasLiveTraces()) {
      return;
    }
    LogicalTasks engine = LogicalTasks.active();
    if (engine == null) {
      trackSampledSlot(-1);
      return;
    }
    ContinuableScope scope = top;
    LogicalTask task = scope != null ? runningTask(scope) : null;
    trackSampledSlot(task != null ? LogicalTasks.currentThreadSlot() : -1);
    LogicalTask segment;
    if (task != null && task.isInline()) {
      // an inline task (stream subtask, relay, dispatch) has no segment: the open one continues
      segment = openSegment;
    } else {
      segment = task != null && task.ownsSegments() ? task : null;
    }
    if (segment != null
        && openSegment != null
        && segment != openSegment
        && segment.id() == openSegment.id()
        && segment.isRemoteCall()) {
      // a delivery run inside the drain run of the same remote call: the open segment continues
      segment.onNestedRun(openSegmentSpanId, engine.currentTicks());
      segment = openSegment;
    }
    if (segment != null && segment == waitingTask) {
      // back on top mid-wait (a task run while waiting ended, or a remount): still blocked
      segment = null;
    }
    if (segment != openSegment) {
      if (segment != null && openSegment == null && ThreadSupport.isVirtual()) {
        // a virtual thread mounting after a park: the task that unparked it ended its wait
        LogicalTasks.onWake(segment);
        // the edge precedes the segment this remount opens, so the gap before it is the wait
        LogicalTasks.wakeClientCall(scope.context);
      }
      if (segment != null && openSegment != null) {
        LogicalTasks.completeFromDelivery(openSegment, segment);
      }
      long now = engine.currentTicks();
      endOpenSegment(now);
      openSegment = segment;
      openSegmentStartTicks = now;
      openSegmentSpanId = 0;
      openSegmentRootFallback =
          segment != null && LogicalTasks.isRootFallback(scope.context, segment);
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
   * Returns the task the top activation {@code scope} runs in. A re-attached keyless request
   * context runs inside the task below it, so no root-fallback segment splits that task's.
   */
  private LogicalTask runningTask(ContinuableScope scope) {
    LogicalTask task = LogicalTasks.taskOf(scope.context);
    if (task != null && LogicalTasks.isRootFallback(scope.context, task)) {
      LogicalTask below = reattachingTask(scope.context, task.trace());
      if (below != null && below != task) { // below == root: inline under it, still a fallback
        return below;
      }
    }
    return task;
  }

  /**
   * Returns {@code context}, about to be pushed, with the CPA task its activation runs in when it
   * names none. With {@link LogicalTasks#INLINE_DETACHED}, a non-root span of a sampled trace
   * activated while this stack runs no sampled task runs inline under the root: no root segment.
   */
  Context withLogicalTask(Context context) {
    if (sampledSlot >= 0
        || !LogicalTasks.INLINE_DETACHED
        || !LogicalTasks.hasLiveTraces()
        || context.get(LogicalTask.CONTEXT_KEY) != null) {
      return context;
    }
    LogicalTraceState trace = LogicalTasks.traceOf(context);
    AgentSpan span = AgentSpan.fromContext(context);
    if (trace == null || span == null || span.getSpanId() == trace.localRootSpanId) {
      return context;
    }
    return context.with(LogicalTask.CONTEXT_KEY, trace.rootInlineView());
  }

  /**
   * Ends the open segment before this stack's thread blocks; see {@link
   * LogicalTasks.ThreadHooks#beginWait}. A nested wait, or one with no open segment, ends nothing.
   */
  LogicalTask beginWait() {
    LogicalTask segment = openSegment;
    if (segment == null || waitingTask != null) {
      return null;
    }
    LogicalTasks engine = LogicalTasks.active();
    if (engine == null) {
      return null;
    }
    endOpenSegment(engine.currentTicks());
    waitingTask = segment;
    return segment;
  }

  /** Returns the task whose segment is open on this stack, or {@code null}. */
  LogicalTask openSegmentTask() {
    return openSegment;
  }

  /**
   * Splits the open segment of {@code waiting} around a park of this stack's thread that began at
   * {@code parkTicks}: the segment ends there, the edge from {@code unparker} (if not {@code null})
   * is emitted at wake, and the segment restarts after it. A segment that is no longer open, or
   * began after the park, stays as it is.
   */
  void splitOpenSegment(LogicalTask waiting, long parkTicks, @Nullable LogicalTask unparker) {
    LogicalTasks engine = LogicalTasks.active();
    if (engine == null
        || openSegment != waiting
        || waitingTask != null
        || parkTicks <= openSegmentStartTicks) {
      return;
    }
    waiting.emitSegment(
        openSegmentSpanId, openSegmentStartTicks, parkTicks, openSegmentRootFallback);
    if (unparker != null) {
      LogicalTasks.emitWakeEdge(unparker, waiting);
    }
    openSegmentStartTicks = engine.currentTicks();
  }

  /** Ends the wait that {@link #beginWait} returned {@code waiting} for: its segment reopens. */
  void endWait(LogicalTask waiting) {
    if (waiting != null && waiting == waitingTask) {
      waitingTask = null;
      syncLogicalTask();
    }
  }

  /**
   * Ends the wait of the task that issued the bounded client call {@code call}; see {@link
   * LogicalTasks.ThreadHooks#endCallerWait}. The thread must have issued the call and still run the
   * segment it was in: a segment opened since (another task ran, a virtual thread remounted) means
   * the thread did not stay blocked, so no time is moved.
   */
  boolean endCallerWait(LogicalTask call) {
    LogicalTasks engine = LogicalTasks.active();
    LogicalTask segment = openSegment;
    LogicalTask caller = call.issuer();
    if (engine == null
        || segment == null
        || caller == null
        || waitingTask != null
        || !call.ownsSegments()
        || call.issuerThread() != Thread.currentThread()
        || segment.id() != caller.id()
        || openSegmentStartTicks > call.forkTicks()) {
      return false;
    }
    if (!call.claimCallerEdge()) {
      return false;
    }
    call.trace().emitEdge(call.id(), caller.id(), LogicalTaskSink.COMPLETE);
    if (openSegmentStartTicks < call.forkTicks()) {
      segment.emitSegment(
          openSegmentSpanId, openSegmentStartTicks, call.forkTicks(), openSegmentRootFallback);
    }
    // the caller runs again from here: the gap before it is the call's window
    openSegmentStartTicks = engine.currentTicks();
    return true;
  }

  /**
   * Returns the innermost recorded task of {@code trace} on this stack (inline tasks run in the
   * segment below them). A task of unknown readiness is a callback run inline by the task that
   * completed its input, below it, which is credited: the callback's input edge is a registration
   * stamp. A root finished directly in an activation naming no task of {@code trace} (a stored
   * request context re-attached by a callback) cannot complete itself: the task below is credited.
   */
  LogicalTask completingTask(LogicalTraceState trace) {
    LogicalTask result = null;
    LogicalTask inline = null;
    ContinuableScope scope = top;
    Iterator<ContinuableScope> below = null;
    while (scope != null) {
      LogicalTask task = LogicalTasks.taskOf(scope.context);
      if (task == null || task.trace() != trace) {
        break; // the thread left this trace's activations
      }
      boolean reattached =
          result == null && inline == null && scope.context.get(LogicalTask.CONTEXT_KEY) != task;
      if (task.isInline()) {
        if (inline == null) {
          inline = task;
        }
      } else if (task != result && !reattached) {
        result = task;
        if (task.readyKnown()) {
          break;
        }
      }
      if (below == null) {
        below = stack.iterator();
      }
      scope = below.hasNext() ? below.next() : null;
    }
    if (result == null && inline != null) {
      return inline.recorded(); // no recorded activation below: its samples carry the parent id
    }
    return result;
  }

  /**
   * Returns the innermost task of {@code trace} named below {@code context}, this stack's top
   * activation, when the activations above it name none (a stored request context re-attached by a
   * callback); {@code null} otherwise. See {@link LogicalTasks.ThreadHooks#reattachingTask}.
   */
  LogicalTask reattachingTask(Context context, LogicalTraceState trace) {
    ContinuableScope scope = top;
    if (scope == null || scope.context != context) {
      return null;
    }
    Iterator<ContinuableScope> deeper = null; // allocated only below the second activation
    while (scope != null) {
      LogicalTask task = LogicalTasks.taskOf(scope.context);
      if (task == null || task.trace() != trace) {
        return null; // the thread left this trace's activations
      }
      if (scope.context.get(LogicalTask.CONTEXT_KEY) == task) {
        return scope == top ? null : task.recorded();
      }
      if (scope == top) {
        scope = stack.peek(); // no index on an ArrayDeque: peek reads the parent, no iterator
      } else {
        if (deeper == null) {
          deeper = stack.iterator();
          deeper.next(); // the parent, already visited
        }
        scope = deeper.hasNext() ? deeper.next() : null;
      }
    }
    return null;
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
    if (previous.openSegment != null && ThreadSupport.isVirtual()) {
      LogicalTasks.dropUnparker(); // a virtual thread unmounting: an unpark so far woke nothing
    }
    previous.endOpenSegment(engine.currentTicks());
    previous.trackSampledSlot(-1);
    profilerTaskId = previous.profilerTaskId;
    previous.profilerTaskId = 0;
    syncLogicalTask();
  }

  /** Called on a virtual thread about to unmount, before its scopes are swapped out. */
  void blockInClientCall() {
    ContinuableScope scope = top;
    if (scope != null && LogicalTasks.hasLiveTraces()) {
      LogicalTasks.blockInClientCall(scope.context);
    }
  }

  /** Called on a virtual thread about to unmount: ends its segment and clears the carrier's id. */
  void suspendLogicalTask() {
    LogicalTasks engine = LogicalTasks.active();
    if (engine == null) {
      return;
    }
    if (openSegment != null && ThreadSupport.isVirtual()) {
      LogicalTasks.dropUnparker(); // an unpark so far woke nothing
    }
    endOpenSegment(engine.currentTicks());
    trackSampledSlot(-1);
    if (profilerTaskId != 0) {
      engine.setCurrentTaskId(0);
      profilerTaskId = 0;
    }
  }

  /**
   * Moves this stack's count to {@code slot} (-1: none), so a hook on a thread whose stack runs no
   * sampled task skips its context lookup; see {@link LogicalTasks#mayRunSampledTask}.
   */
  private void trackSampledSlot(int slot) {
    if (slot != sampledSlot) {
      if (sampledSlot >= 0) {
        LogicalTasks.exitSampledThread(sampledSlot);
      }
      if (slot >= 0) {
        LogicalTasks.enterSampledThread(slot);
      }
      sampledSlot = slot;
    }
  }

  /** Whether this stack counts in a {@link LogicalTasks#mayRunSampledTask} slot (for tests). */
  boolean countsAsSampledThread() {
    return sampledSlot >= 0;
  }

  private void endOpenSegment(long endTicks) {
    if (openSegment != null) {
      openSegment.emitSegment(
          openSegmentSpanId, openSegmentStartTicks, endTicks, openSegmentRootFallback);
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
