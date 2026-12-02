package datadog.trace.instrumentation.spark;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.NoopAgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.SpanBuilder;
import datadog.trace.util.AgentTaskScheduler;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Tracks task lifetimes without making the shared scheduler wait for Spark callbacks. */
final class DatabricksTaskTraces {
  private static final Logger log = LoggerFactory.getLogger(DatabricksTaskTraces.class);
  static final long NO_IDLE_ROOTS = Long.MAX_VALUE;
  private static final long MAX_WAKE_DELAY_NANOS = SECONDS.toNanos(30);

  private final int maxRoots;
  private final long idleNanos;
  private final Map<TaskRun, Root> roots = new HashMap<>();
  private final Map<DDTraceId, Root> rootsByTraceId = new HashMap<>();
  private final Set<Root> idleRoots = new LinkedHashSet<>();
  private final Map<TaskRun, FinishedContext> finished;
  private final Map<AgentSpan, Root> entries = new IdentityHashMap<>();
  private AgentTaskScheduler.Scheduled<Runnable> idleCheck;
  private boolean closed;

  DatabricksTaskTraces(int maxRoots, long idleNanos) {
    this.maxRoots = maxRoots;
    this.idleNanos = idleNanos;
    this.finished = new RemoveEldestHashMap<>(maxRoots);
  }

  synchronized AgentSpan startEntry(
      TaskRun task, long time, SpanBuilder builder, Supplier<AgentSpan> startRoot) {
    Root root = roots.get(task);
    if (root == null) {
      FinishedContext context = finished.get(task);
      if (context != null) {
        return builder.asChildOf(context).start();
      }
    }
    // SQL executions do not have the listener's job or stage limits. Cap new entries here;
    // jobs and stages under already tracked entries are bounded by their listener maps.
    if (entries.size() >= maxRoots || (root == null && (closed || roots.size() >= maxRoots))) {
      return null;
    }
    if (root == null) {
      root = new Root(task, startRoot.get(), time);
      roots.put(task, root);
      rootsByTraceId.put(root.span.getTraceId(), root);
    }
    AgentSpan child = builder.asChildOf(root.span.spanContext()).start();
    if (root.activeEntries == 0) {
      idleRoots.remove(root);
    }
    registerEntry(child, root, time);
    return child;
  }

  private void registerEntry(AgentSpan span, Root root, long time) {
    entries.put(span, root);
    ++root.activeEntries;
    root.recordWork(time);
  }

  synchronized void recordWork(AgentSpan span, long time) {
    if (span == null) {
      return;
    }
    Root root = rootsByTraceId.get(span.getTraceId());
    if (root != null) {
      root.recordWork(time);
    }
  }

  synchronized boolean isTracking(AgentSpan span) {
    return entries.containsKey(span);
  }

  synchronized void finishEntry(AgentSpan span, long time) {
    if (finishEntry(span, time, System.nanoTime()) && idleCheck == null) {
      scheduleIdleCheck(idleNanos);
    }
  }

  /** Returns true when a root becomes idle and needs a timeout check. */
  @VisibleForTesting
  synchronized boolean finishEntry(AgentSpan span, long time, long nowNanos) {
    Root root = entries.remove(span);
    boolean activeEntry = root != null;
    if (root == null && span != null) {
      root = rootsByTraceId.get(span.getTraceId());
    }
    if (root == null) {
      return false;
    }
    root.recordWork(time);
    if (activeEntry && --root.activeEntries == 0) {
      root.idleSinceNanos = nowNanos;
      idleRoots.add(root);
      return true;
    }
    return false;
  }

  private void scheduleIdleCheck(long delayNanos) {
    // Cancellation clears the callback but does not remove the queued timer.
    idleCheck =
        AgentTaskScheduler.get()
            .schedule(this::runIdleCheck, Math.min(delayNanos, MAX_WAKE_DELAY_NANOS), NANOSECONDS);
  }

  private void runIdleCheck() {
    List<Root> expired = new ArrayList<>();
    synchronized (this) {
      idleCheck = null;
      long delay = detachExpiredRoots(System.nanoTime(), expired);
      if (delay != NO_IDLE_ROOTS) {
        scheduleIdleCheck(delay);
      }
    }
    finishRoots(expired);
  }

  /** Finishes expired roots and returns the delay until the next idle root expires. */
  @VisibleForTesting
  long finishIdle(long nowNanos) {
    List<Root> expired = new ArrayList<>();
    long delay;
    synchronized (this) {
      delay = detachExpiredRoots(nowNanos, expired);
    }
    finishRoots(expired);
    return delay;
  }

  private long detachExpiredRoots(long nowNanos, List<Root> expired) {
    // Roots enter this set in deadline order since they share one idle timeout.
    Iterator<Root> idle = idleRoots.iterator();
    while (idle.hasNext()) {
      Root root = idle.next();
      long remaining = idleNanos - (nowNanos - root.idleSinceNanos);
      if (remaining > 0) {
        return remaining;
      }
      idle.remove();
      roots.remove(root.task);
      rootsByTraceId.remove(root.span.getTraceId());
      finished.put(root.task, new FinishedContext(root.span.getTraceId(), root.span.getSpanId()));
      expired.add(root);
    }
    return NO_IDLE_ROOTS;
  }

  void close() {
    List<Root> remaining;
    synchronized (this) {
      closed = true;
      if (idleCheck != null) {
        idleCheck.cancel();
        idleCheck = null;
      }
      remaining = new ArrayList<>(roots.values());
      roots.clear();
      rootsByTraceId.clear();
      idleRoots.clear();
      entries.clear();
      finished.clear();
    }
    finishRoots(remaining);
  }

  private static void finishRoots(List<Root> roots) {
    // Trace publication can call user interceptors. Do not hold the tracker lock here.
    for (Root root : roots) {
      try {
        root.finish();
      } catch (RuntimeException e) {
        log.debug("Could not finish a Databricks task trace", e);
      }
    }
  }

  static final class TaskRun {
    final String jobId;
    final String jobRunId;
    final String taskRunId;
    final int attempt;

    TaskRun(String jobId, String jobRunId, String taskRunId, int attempt) {
      this.jobId = jobId;
      this.jobRunId = jobRunId;
      this.taskRunId = taskRunId;
      this.attempt = attempt;
    }

    @Override
    public boolean equals(Object other) {
      if (!(other instanceof TaskRun)) {
        return false;
      }
      TaskRun run = (TaskRun) other;
      return attempt == run.attempt
          && jobId.equals(run.jobId)
          && Objects.equals(jobRunId, run.jobRunId)
          && taskRunId.equals(run.taskRunId);
    }

    @Override
    public int hashCode() {
      int hash = 31 * jobId.hashCode() + Objects.hashCode(jobRunId);
      return 31 * (31 * hash + taskRunId.hashCode()) + attempt;
    }
  }

  private static final class Root {
    private final TaskRun task;
    private final AgentSpan span;
    private int activeEntries;
    private long lastWorkMillis;
    private long idleSinceNanos;

    Root(TaskRun task, AgentSpan span, long time) {
      this.task = task;
      this.span = span;
      this.lastWorkMillis = time;
    }

    private void recordWork(long time) {
      lastWorkMillis = Math.max(lastWorkMillis, time);
    }

    private void finish() {
      span.finish(lastWorkMillis * 1000);
    }
  }

  /** Retains IDs without keeping the finished span or its trace collector alive. */
  private static final class FinishedContext implements AgentSpanContext {
    private final DDTraceId traceId;
    private final long spanId;

    FinishedContext(DDTraceId traceId, long spanId) {
      this.traceId = traceId;
      this.spanId = spanId;
    }

    @Override
    public DDTraceId getTraceId() {
      return traceId;
    }

    @Override
    public long getSpanId() {
      return spanId;
    }

    @Override
    public AgentTraceCollector getTraceCollector() {
      return NoopAgentTraceCollector.INSTANCE;
    }

    @Override
    public int getSamplingPriority() {
      return PrioritySampling.UNSET;
    }

    @Override
    public Iterable<Map.Entry<String, String>> baggageItems() {
      return Collections.emptyList();
    }

    @Override
    public PathwayContext getPathwayContext() {
      return null;
    }

    @Override
    public boolean isRemote() {
      return false;
    }
  }
}
