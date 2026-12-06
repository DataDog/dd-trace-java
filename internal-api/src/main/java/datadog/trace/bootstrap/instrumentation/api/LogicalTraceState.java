package datadog.trace.bootstrap.instrumentation.api;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;

/**
 * CPA state of one sampled local trace; unsampled traces have none. Emission stops once {@link
 * #budget} or {@link #deadlineNanos} runs out, bounding a trace whose context leaks; the trace
 * stops counting as live when its root finishes or a sweep finds it expired or unreachable. While
 * its root is unfinished and it is unexpired, a trace whose budget runs out first draws more in
 * chunks from the JVM's {@link ExtraBudget}, up to a hard maximum per trace.
 */
public final class LogicalTraceState {
  /** Task id of the local root span's task. */
  public static final int ROOT_TASK_ID = 1;

  public final long localRootSpanId;

  /** {@link System#nanoTime()} after which nothing is emitted. */
  public final long deadlineNanos;

  /** Remaining events; the root anchor uses a reserved slot so a full budget still closes. */
  final AtomicInteger budget;

  /** The JVM-wide bucket extra budget is drawn from, or {@code null} for a fixed budget. */
  @Nullable private final ExtraBudget extra;

  /** Most slots this trace may hold in all, its own budget included. */
  private final int maxBudget;

  /** Slots drawn from {@link #extra} at once. */
  private final int extraChunk;

  /** Children of one task recorded one by one; see {@link LogicalTask#MAX_CHILDREN}. */
  final int maxChildren;

  /** Slots held in all: the starting budget and every chunk drawn; guarded by {@code this}. */
  private int slotsHeld;

  /** Set once the budget refused an event or a task; flags the root anchor. */
  private volatile boolean budgetExhausted;

  /** Ticks when the budget first refused something, 0 before; the root anchor tells it. */
  private volatile long truncatedAtTicks;

  /** Last minted task id; ids are per-trace and monotonic from {@link #ROOT_TASK_ID}. */
  final AtomicInteger nextTaskId = new AtomicInteger(ROOT_TASK_ID);

  final LogicalTaskSink sink;
  final long rootStartTicks;
  final LogicalTask rootTask;

  /** Id of the thread that started the root span; the root task runs there without a fallback. */
  final long rootThreadId = Thread.currentThread().getId();

  /** Inline view of the root, for activations that must not open a root segment. */
  private final LogicalTask rootInlineView;

  /** The summary tasks of parents that went past the child cap, flushed when the root ends. */
  private final ConcurrentLinkedQueue<LogicalTask> summaries = new ConcurrentLinkedQueue<>();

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
    this(
        sink,
        localRootSpanId,
        deadlineNanos,
        budget,
        rootStartTicks,
        null,
        budget,
        0,
        LogicalTask.MAX_CHILDREN);
  }

  LogicalTraceState(
      LogicalTaskSink sink,
      long localRootSpanId,
      long deadlineNanos,
      int budget,
      long rootStartTicks,
      @Nullable ExtraBudget extra,
      int maxBudget,
      int extraChunk,
      int maxChildren) {
    this.sink = sink;
    this.localRootSpanId = localRootSpanId;
    this.deadlineNanos = deadlineNanos;
    this.budget = new AtomicInteger(budget);
    this.slotsHeld = budget;
    this.extra = extra;
    this.maxBudget = maxBudget;
    this.extraChunk = extraChunk;
    this.maxChildren = maxChildren;
    this.rootStartTicks = rootStartTicks;
    this.rootTask = LogicalTask.root(this);
    this.rootInlineView = LogicalTask.inlineUnder(rootTask);
    this.liveTrace = LogicalTasks.onTraceStarted(this);
  }

  /** The open bounded client call of the span {@code spanId}, or {@code null} if it has none. */
  LogicalTask openCall(long spanId) {
    ConcurrentHashMap<Long, LogicalTask> calls = openCalls;
    return calls != null ? calls.get(spanId) : null;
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

  /**
   * Consumes one budget slot; returns whether the caller may emit one event. A call that finds the
   * budget spent first tries to draw a chunk ({@link #drawExtra}); only a refused draw leaves the
   * budget as it was, without this call's slot, and flags the trace.
   */
  boolean tryEmit() {
    int left = budget.decrementAndGet();
    while (left <= 0) {
      if (!drawExtra()) {
        budget.incrementAndGet();
        markBudgetExhausted();
        return false;
      }
      left = budget.get();
    }
    return System.nanoTime() < deadlineNanos;
  }

  /**
   * Takes one budget slot for an event of this trace that is written outside this package, such as
   * a traced wait, so the task events' budget bounds it too; returns whether it may be written.
   */
  public boolean tryEmitEvent() {
    return tryEmit();
  }

  /**
   * Adds one chunk to the budget for a trace that is still running: root unfinished, unexpired,
   * under {@link #maxBudget}, and the JVM's bucket holds the chunk. Returns whether the budget now
   * has slots (a racing thread may have drawn them first).
   */
  private boolean drawExtra() {
    ExtraBudget bucket = extra;
    if (bucket == null || liveTrace.isEnded() || isExpired()) {
      return false;
    }
    synchronized (this) {
      if (budget.get() > 1) {
        return true;
      }
      int chunk = Math.min(extraChunk, maxBudget - slotsHeld);
      if (chunk <= 0 || !bucket.take(chunk, System.nanoTime())) {
        return false;
      }
      slotsHeld += chunk;
      budget.addAndGet(chunk);
      return true;
    }
  }

  /** Flags the trace and stamps the first refusal, which the root anchor tells. */
  private void markBudgetExhausted() {
    if (truncatedAtTicks == 0) {
      truncatedAtTicks = sink.currentTicks();
    }
    budgetExhausted = true;
  }

  /** Whether the deadline passed: late events of the trace are dropped. */
  boolean isExpired() {
    return System.nanoTime() >= deadlineNanos;
  }

  /** Whether the root of this trace finished (or the trace was swept): no work is waited on. */
  boolean isEnded() {
    return liveTrace.isEnded();
  }

  /** Returns whether a later {@link #tryEmit()} can still succeed. */
  boolean isLive() {
    return (budget.get() > 1 || drawExtra()) && System.nanoTime() < deadlineNanos;
  }

  /** {@link #isLive()} for a new task, which is not recorded when this returns {@code false}. */
  boolean admitsTask() {
    if (isLive()) {
      return true;
    }
    if (budget.get() <= 1) {
      markBudgetExhausted();
    }
    return false;
  }

  /** Whether the budget refused an event or a task; a refusal past the deadline does not count. */
  boolean budgetExhausted() {
    return budgetExhausted;
  }

  /** Ticks of the first refusal that flagged the trace, 0 if none did. */
  long truncatedAtTicks() {
    return truncatedAtTicks;
  }

  void addSummary(LogicalTask summary) {
    summaries.add(summary);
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
   * trace a sweep already ended. A summary task of children past the cap whose members recorded
   * nothing gets a marker first, so that its type is known.
   */
  boolean emitRoot(long spanId, String taskType, int completerTaskId, long endTicks) {
    if (!liveTrace.end() || isExpired()) {
      return false;
    }
    for (LogicalTask summary : summaries) {
      summary.flushSummary(spanId);
    }
    if (completerTaskId > ROOT_TASK_ID) {
      sink.recordLogicalEdge(
          localRootSpanId, completerTaskId, ROOT_TASK_ID, LogicalTaskSink.COMPLETE);
    }
    sink.recordRootAnchor(
        localRootSpanId,
        spanId,
        taskType,
        rootStartTicks,
        endTicks,
        budgetExhausted,
        truncatedAtTicks);
    return true;
  }

  /**
   * Emits one edge of this trace when the budget allows it; a 0 source is an external input. A
   * COMPLETE or JOIN_AND self-edge is dropped without spending budget: it links no two tasks, e.g.
   * when an inline child (a stream subtask) reports its parent's id, or two members of one summary
   * task complete each other. A JOIN_OR self-edge is kept: it tells that the task itself satisfied
   * its OR group.
   */
  public void emitEdge(int fromTaskId, int toTaskId, byte kind) {
    emitEdge(fromTaskId, toTaskId, kind, 0);
  }

  /** Like {@link #emitEdge(int, int, byte)}, stamped {@code ticks}; a tick of 0 or less is now. */
  void emitEdge(int fromTaskId, int toTaskId, byte kind, long ticks) {
    if (fromTaskId == toTaskId && kind != LogicalTaskSink.JOIN_OR) {
      return;
    }
    if (tryEmit()) {
      if (ticks > 0) {
        sink.recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind, ticks);
      } else {
        sink.recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
      }
    }
  }

  /**
   * Like {@link #emitEdge(int, int, byte)}, for an input that the calling thread just completed.
   * Call it only on the completing thread itself, never for an edge sent at registration or by a
   * thread that waited: the sink names the calling thread as the completer.
   */
  public void emitEdgeByCompleter(int fromTaskId, int toTaskId, byte kind) {
    if (fromTaskId == toTaskId && kind != LogicalTaskSink.JOIN_OR) {
      return;
    }
    if (tryEmit()) {
      sink.recordLogicalEdgeByCompleter(localRootSpanId, fromTaskId, toTaskId, kind);
    }
  }

  /** Whether the sink stamps an edge with the tick it is given, so an edge can be sent late. */
  boolean sinkSupportsEdgeTicks() {
    return sink.supportsEdgeTicks();
  }
}
