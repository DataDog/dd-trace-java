package datadog.trace.instrumentation.spark;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.SpanBuilder;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Task roots and their descendants, confined to the Spark listener's monitor. */
final class DatabricksTaskTraces {
  static final long NO_IDLE_ROOTS = Long.MAX_VALUE;

  private final int maxRoots;
  private final long idleNanos;
  private final Map<TaskRun, Root> roots = new HashMap<>();
  private final Map<TaskRun, FinishedContext> finished;
  private final Map<AgentSpan, Root> children = new IdentityHashMap<>();
  private boolean closed;

  DatabricksTaskTraces(int maxRoots, long idleNanos) {
    this.maxRoots = maxRoots;
    this.idleNanos = idleNanos;
    this.finished = new RemoveEldestHashMap<>(maxRoots);
  }

  AgentSpan startEntry(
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
    if (children.size() >= maxRoots || (root == null && (closed || roots.size() >= maxRoots))) {
      return null;
    }
    if (root == null) {
      root = new Root(startRoot.get(), time);
      roots.put(task, root);
    }
    AgentSpan child = builder.asChildOf(root.span.spanContext()).start();
    track(child, root, time);
    return child;
  }

  void trackChild(AgentSpan child, AgentSpan parent, long time) {
    Root root = children.get(parent);
    if (root != null) {
      track(child, root, time);
    }
  }

  private void track(AgentSpan span, Root root, long time) {
    children.put(span, root);
    ++root.activeChildren;
    root.recordWork(time);
  }

  void recordWork(AgentSpan span, long time) {
    Root root = children.get(span);
    if (root != null) {
      root.recordWork(time);
    }
  }

  /** Returns true when a root becomes idle and needs a timeout check. */
  boolean finishChild(AgentSpan span, long time, long nowNanos) {
    Root root = children.remove(span);
    if (root == null) {
      return false;
    }
    root.recordWork(time);
    if (--root.activeChildren == 0) {
      root.idleSinceNanos = nowNanos;
      return true;
    }
    return false;
  }

  /** Finishes expired roots and returns the delay until the next idle root expires. */
  long finishIdle(long nowNanos) {
    long delay = NO_IDLE_ROOTS;
    Iterator<Map.Entry<TaskRun, Root>> entries = roots.entrySet().iterator();
    while (entries.hasNext()) {
      Map.Entry<TaskRun, Root> entry = entries.next();
      Root root = entry.getValue();
      if (root.activeChildren == 0) {
        long remaining = idleNanos - (nowNanos - root.idleSinceNanos);
        if (remaining <= 0) {
          finish(entry.getKey(), root);
          entries.remove();
        } else {
          delay = Math.min(delay, remaining);
        }
      }
    }
    return delay;
  }

  void close() {
    closed = true;
    roots.forEach(this::finish);
    roots.clear();
    children.clear();
  }

  private void finish(TaskRun task, Root root) {
    finished.put(task, new FinishedContext(root.span.getTraceId(), root.span.getSpanId()));
    root.span.finish(root.lastWorkMillis * 1000);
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
    private final AgentSpan span;
    private int activeChildren;
    private long lastWorkMillis;
    private long idleSinceNanos;

    Root(AgentSpan span, long time) {
      this.span = span;
      this.lastWorkMillis = time;
    }

    private void recordWork(long time) {
      lastWorkMillis = Math.max(lastWorkMillis, time);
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
      return null;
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
