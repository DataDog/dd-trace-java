package datadog.trace.bootstrap.instrumentation.api;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CPA state of one sampled local trace; unsampled traces have none. Emission stops once {@link
 * #budget} or {@link #deadlineNanos} runs out, bounding a trace whose context leaks; the trace
 * stops counting as live when its root finishes or a sweep finds it expired or unreachable.
 */
public final class LogicalTraceState {
  /** Task id of the local root span's task. */
  public static final int ROOT_TASK_ID = 1;

  public final long localRootSpanId;

  /** {@link System#nanoTime()} after which nothing is emitted. */
  public final long deadlineNanos;

  /** Remaining events; the root anchor uses a reserved slot so a full budget still closes. */
  final AtomicInteger budget;

  /** Set once the budget refused an event or a task; flags the root anchor. */
  private volatile boolean budgetExhausted;

  /** Last minted task id; ids are per-trace and monotonic from {@link #ROOT_TASK_ID}. */
  final AtomicInteger nextTaskId = new AtomicInteger(ROOT_TASK_ID);

  final LogicalTaskSink sink;
  final long rootStartTicks;
  final LogicalTask rootTask;

  /** Inline view of the root, for activations that must not open a root segment. */
  private final LogicalTask rootInlineView;

  /** Bounded client calls not yet closed, by span id; created by the first one. */
  private volatile ConcurrentHashMap<Long, LogicalTask> openCalls;

  /** Its entry in the live-trace registry; ending it also stops the root anchor. */
  final LogicalTasks.LiveTrace liveTrace;

  LogicalTraceState(
      LogicalTaskSink sink,
      long localRootSpanId,
      long deadlineNanos,
      int budget,
      long rootStartTicks) {
    this.sink = sink;
    this.localRootSpanId = localRootSpanId;
    this.deadlineNanos = deadlineNanos;
    this.budget = new AtomicInteger(budget);
    this.rootStartTicks = rootStartTicks;
    this.rootTask = LogicalTask.root(this);
    this.rootInlineView = LogicalTask.inlineUnder(rootTask);
    this.liveTrace = LogicalTasks.onTraceStarted(this);
  }

  /** The bounded client calls not yet closed, or {@code null} if the trace never had one. */
  Iterable<LogicalTask> openCalls() {
    ConcurrentHashMap<Long, LogicalTask> calls = openCalls;
    return calls != null ? calls.values() : null;
  }

  boolean hasOpenCall(long spanId) {
    ConcurrentHashMap<Long, LogicalTask> calls = openCalls;
    return calls != null && calls.containsKey(spanId);
  }

  void addOpenCall(long spanId, LogicalTask call) {
    ConcurrentHashMap<Long, LogicalTask> calls = openCalls;
    if (calls == null) {
      synchronized (this) {
        calls = openCalls;
        if (calls == null) {
          openCalls = calls = new ConcurrentHashMap<>();
        }
      }
    }
    calls.put(spanId, call);
  }

  LogicalTask removeOpenCall(long spanId) {
    ConcurrentHashMap<Long, LogicalTask> calls = openCalls;
    return calls != null ? calls.remove(spanId) : null;
  }

  /** Consumes one budget slot; returns whether the caller may emit one event. */
  boolean tryEmit() {
    if (budget.decrementAndGet() <= 0) {
      budgetExhausted = true;
      return false;
    }
    return System.nanoTime() < deadlineNanos;
  }

  /** Whether the deadline passed: late events of the trace are dropped. */
  boolean isExpired() {
    return System.nanoTime() >= deadlineNanos;
  }

  /** Returns whether a later {@link #tryEmit()} can still succeed. */
  boolean isLive() {
    return budget.get() > 1 && System.nanoTime() < deadlineNanos;
  }

  /** {@link #isLive()} for a new task, which is not recorded when this returns {@code false}. */
  boolean admitsTask() {
    if (isLive()) {
      return true;
    }
    if (budget.get() <= 1) {
      budgetExhausted = true;
    }
    return false;
  }

  /** Whether the budget refused an event or a task; a refusal past the deadline does not count. */
  boolean budgetExhausted() {
    return budgetExhausted;
  }

  int mintTaskId() {
    return nextTaskId.incrementAndGet();
  }

  /** Returns the root task; it has id {@link #ROOT_TASK_ID}. */
  public LogicalTask rootTask() {
    return rootTask;
  }

  /**
   * Returns an inline task under the root: its activations carry the root's id and fork from the
   * root, but open no segment.
   */
  public LogicalTask rootInlineView() {
    return rootInlineView;
  }

  /**
   * Emits the root task's {@link LogicalTaskSink#ANCHOR} once, spanning local root span start to
   * {@code endTicks}; its active time comes from its segments. A {@code completerTaskId} other than
   * the root first gets a COMPLETE edge into the root. Anchor and edge are the critical-path sink,
   * so they bypass the regular budget but not the deadline; the anchor carries {@link
   * LogicalTaskSink#BUDGET_EXHAUSTED} once the budget refused anything. Nothing is emitted for a
   * trace a sweep already ended.
   */
  boolean emitRoot(long spanId, String taskType, int completerTaskId, long endTicks) {
    if (!liveTrace.end() || isExpired()) {
      return false;
    }
    if (completerTaskId > ROOT_TASK_ID) {
      sink.recordLogicalEdge(
          localRootSpanId, completerTaskId, ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
    }
    sink.recordRootAnchor(
        localRootSpanId, spanId, taskType, rootStartTicks, endTicks, budgetExhausted);
    return true;
  }

  /**
   * Emits one edge of this trace when the budget allows it; a 0 source is an external input. A
   * COMPLETE or JOIN_AND self-edge is dropped without spending budget: it links no two tasks, e.g.
   * when an inline child (past {@link LogicalTask#MAX_CHILDREN}) reports its parent's id. A JOIN_OR
   * self-edge is kept: it tells that the task itself satisfied its OR group.
   */
  public void emitEdge(int fromTaskId, int toTaskId, byte kind) {
    if (fromTaskId == toTaskId && kind != LogicalTaskSink.JOIN_OR) {
      return;
    }
    if (tryEmit()) {
      sink.recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
    }
  }
}
