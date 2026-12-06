// Copyright 2026 Datadog, Inc.
package datadog.trace.agent.test;

import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A profiling integration whose CPA sink records every segment and edge of a test, in arrival
 * order, for the tests of the futures and clients that link tasks.
 */
public class CpaEdgeRecorder extends TestProfilingContextIntegration {
  /** One recorded segment of a task. */
  public static final class Segment {
    public final int taskId;
    public final String type;
    public final long start;
    public final long end;

    Segment(int taskId, String type, long start, long end) {
      this.taskId = taskId;
      this.type = type;
      this.start = start;
      this.end = end;
    }

    @Override
    public String toString() {
      return taskId + ":" + type + "[" + start + "," + end + "]";
    }
  }

  // a private lock, handed to the sink instead of read through a synthetic accessor of this class
  private final Object lock = new Object();
  private final List<Segment> segments = new ArrayList<>();
  // from, to, kind
  private final List<int[]> edges = new ArrayList<>();
  private final AtomicLong lastEventNanos = new AtomicLong(System.nanoTime());
  private final LogicalTaskSink sink = new Sink(lock, segments, edges, lastEventNanos);

  /** Appends to the lists of its recorder under the recorder's lock. */
  private static final class Sink implements LogicalTaskSink {
    private final Object lock;
    private final List<Segment> segments;
    private final List<int[]> edges;
    private final AtomicLong lastEventNanos;
    private final AtomicLong ticks = new AtomicLong();

    Sink(Object lock, List<Segment> segments, List<int[]> edges, AtomicLong lastEventNanos) {
      this.lock = lock;
      this.segments = segments;
      this.edges = edges;
      this.lastEventNanos = lastEventNanos;
    }

    @Override
    public long currentTicks() {
      return ticks.updateAndGet(prev -> Math.max(prev + 1, System.nanoTime()));
    }

    @Override
    public void setCurrentTaskId(int taskId) {}

    @Override
    public void recordLogicalTask(
        long localRootSpanId,
        long spanId,
        int taskId,
        String taskType,
        String poolId,
        long readyTicks,
        long startTicks,
        long endTicks,
        byte flags) {
      synchronized (lock) {
        if ((flags & LogicalTaskSink.ANCHOR) == 0) {
          segments.add(new Segment(taskId, taskType, startTicks, endTicks));
        }
      }
      lastEventNanos.set(System.nanoTime());
    }

    @Override
    public void recordLogicalEdge(long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
      synchronized (lock) {
        edges.add(new int[] {fromTaskId, toTaskId, kind});
      }
      lastEventNanos.set(System.nanoTime());
    }
  }

  @Override
  public LogicalTaskSink logicalTaskSink() {
    return sink;
  }

  public void reset() {
    synchronized (lock) {
      segments.clear();
      edges.clear();
    }
  }

  /** The sources of the edges of {@code kind} into {@code to}, in arrival order. */
  public List<Integer> edgesInto(int to, byte kind) {
    List<Integer> from = new ArrayList<>();
    synchronized (lock) {
      for (int[] edge : edges) {
        if (edge[1] == to && edge[2] == kind) {
          from.add(edge[0]);
        }
      }
    }
    return from;
  }

  /** The targets of the edges of {@code kind} out of {@code from}, in arrival order. */
  public List<Integer> edgesFrom(int from, byte kind) {
    List<Integer> to = new ArrayList<>();
    synchronized (lock) {
      for (int[] edge : edges) {
        if (edge[0] == from && edge[2] == kind) {
          to.add(edge[1]);
        }
      }
    }
    return to;
  }

  /** The segments of {@code taskId}, by start. */
  public List<Segment> segmentsOf(int taskId) {
    List<Segment> out = new ArrayList<>();
    synchronized (lock) {
      for (Segment segment : segments) {
        if (segment.taskId == taskId) {
          out.add(segment);
        }
      }
    }
    out.sort((a, b) -> Long.compare(a.start, b.start));
    return out;
  }

  public List<Segment> segments() {
    synchronized (lock) {
      return new ArrayList<>(segments);
    }
  }

  public int edgeCount() {
    synchronized (lock) {
      return edges.size();
    }
  }

  public String describe() {
    synchronized (lock) {
      StringBuilder out = new StringBuilder("segments ").append(segments).append(" edges");
      for (int[] edge : edges) {
        out.append(" [")
            .append(edge[0])
            .append("->")
            .append(edge[1])
            .append(" kind ")
            .append(edge[2]);
        out.append(']');
      }
      return out.toString();
    }
  }

  /** Segments are emitted when a scope closes, which can trail the call's return. */
  public void awaitQuiet() throws InterruptedException {
    long deadline = System.nanoTime() + SECONDS.toNanos(5);
    while (System.nanoTime() - lastEventNanos.get() < 200_000_000L
        && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
  }
}
