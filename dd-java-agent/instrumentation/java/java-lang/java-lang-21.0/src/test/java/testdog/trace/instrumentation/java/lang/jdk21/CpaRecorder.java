package testdog.trace.instrumentation.java.lang.jdk21;

import datadog.context.Context;
import datadog.trace.agent.test.TestProfilingContextIntegration;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Records CPA events, profiler context bindings and wall-clock attach/detach calls, the last two
 * per calling thread name. Binds the thread context like ddprof does.
 */
final class CpaRecorder extends TestProfilingContextIntegration {
  /** One recorded active segment (anchors excluded). */
  record Segment(
      int taskId,
      String taskType,
      String poolId,
      String thread,
      long start,
      long end,
      byte flags) {}

  /** One recorded edge. */
  record Edge(int from, int to, byte kind) {}

  /** One edge recorded for an input that the writing thread completed, and that thread. */
  record CompleterEdge(int from, int to, byte kind, String thread, boolean virtual) {}

  /** One recorded edge with the {@link System#nanoTime} at which the sink received it. */
  record TimedEdge(int from, int to, byte kind, long nanos) {}

  // Loads the records before a sink call does under the recorder's monitor: on JDK 21 that load
  // hung in defineClass1 while a virtual thread's unmount was blocked on the same monitor.
  static {
    new Segment(0, "", "", "", 0, 0, (byte) 0);
    new Edge(0, 0, (byte) 0);
    new TimedEdge(0, 0, (byte) 0, 0);
  }

  private final AtomicLong ticks = new AtomicLong();
  private final List<Segment> segments = new ArrayList<>();
  private final List<Edge> edges = new ArrayList<>();
  private final List<TimedEdge> timedEdges = new ArrayList<>();
  private final List<CompleterEdge> completerEdges = new ArrayList<>();
  // the tick each FORK edge was written with, by target task, for an edge written with one
  private final Map<Integer, Long> forkTicks = new ConcurrentHashMap<>();
  private final Map<String, List<Boolean>> bindings = new ConcurrentHashMap<>();
  private final Map<String, List<String>> filterCalls = new ConcurrentHashMap<>();
  private int anchors;

  private final LogicalTaskSink sink =
      new LogicalTaskSink() {
        @Override
        public long currentTicks() {
          return ticks.incrementAndGet();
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
          synchronized (CpaRecorder.this) {
            if ((flags & LogicalTaskSink.ANCHOR) != 0) {
              anchors++;
            } else {
              segments.add(
                  new Segment(
                      taskId,
                      taskType,
                      poolId,
                      Thread.currentThread().getName(),
                      startTicks,
                      endTicks,
                      flags));
            }
          }
        }

        @Override
        public void recordLogicalEdge(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
          synchronized (CpaRecorder.this) {
            edges.add(new Edge(fromTaskId, toTaskId, kind));
            timedEdges.add(new TimedEdge(fromTaskId, toTaskId, kind, System.nanoTime()));
          }
        }

        @Override
        public void recordLogicalEdge(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind, long edgeTicks) {
          if (kind == LogicalTaskSink.FORK) {
            forkTicks.put(toTaskId, edgeTicks);
          }
          recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
        }

        @Override
        public void recordLogicalEdgeByCompleter(
            long localRootSpanId, int fromTaskId, int toTaskId, byte kind) {
          synchronized (CpaRecorder.this) {
            Thread thread = Thread.currentThread();
            completerEdges.add(
                new CompleterEdge(
                    fromTaskId, toTaskId, kind, thread.getName(), thread.isVirtual()));
          }
          recordLogicalEdge(localRootSpanId, fromTaskId, toTaskId, kind);
        }

        @Override
        public boolean supportsEdgeTicks() {
          return true;
        }
      };

  @Override
  public LogicalTaskSink logicalTaskSink() {
    return sink;
  }

  @Override
  public boolean isThreadContextBindingRequired() {
    return true;
  }

  @Override
  public void setContext(Context context) {
    bindings
        .computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>())
        .add(AgentSpan.fromContext(context) != null);
  }

  @Override
  public void onAttach() {
    super.onAttach();
    filterCalls
        .computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>())
        .add("attach");
  }

  @Override
  public void onDetach() {
    super.onDetach();
    filterCalls
        .computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>())
        .add("detach");
  }

  synchronized void reset() {
    segments.clear();
    edges.clear();
    timedEdges.clear();
    completerEdges.clear();
    forkTicks.clear();
    bindings.clear();
    filterCalls.clear();
    anchors = 0;
  }

  synchronized List<Segment> segments() {
    return new ArrayList<>(segments);
  }

  synchronized List<Edge> edges(byte kind) {
    List<Edge> matching = new ArrayList<>();
    for (Edge edge : edges) {
      if (edge.kind() == kind) {
        matching.add(edge);
      }
    }
    return matching;
  }

  /** The edges into {@code to} that were recorded for an input their writing thread completed. */
  synchronized List<CompleterEdge> completerEdgesInto(int to) {
    List<CompleterEdge> matching = new ArrayList<>();
    for (CompleterEdge edge : completerEdges) {
      if (edge.to() == to) {
        matching.add(edge);
      }
    }
    return matching;
  }

  /** The edges of {@code kind} into {@code to}, with the time each arrived. */
  synchronized List<TimedEdge> edgesInto(int to, byte kind) {
    List<TimedEdge> matching = new ArrayList<>();
    for (TimedEdge edge : timedEdges) {
      if (edge.to() == to && edge.kind() == kind) {
        matching.add(edge);
      }
    }
    return matching;
  }

  /** The tick the FORK edge into {@code to} was written with, or 0 if it was written without. */
  long forkTick(int to) {
    return forkTicks.getOrDefault(to, 0L);
  }

  synchronized int anchors() {
    return anchors;
  }

  /** Profiler context bindings made on {@code thread}: whether each one carried a span. */
  List<Boolean> bindingsOn(String thread) {
    List<Boolean> recorded = bindings.get(thread);
    return recorded != null ? new ArrayList<>(recorded) : List.of();
  }

  /** Wall-clock thread filter calls made on {@code thread}, in order. */
  List<String> filterCallsOn(String thread) {
    List<String> recorded = filterCalls.get(thread);
    return recorded != null ? new ArrayList<>(recorded) : List.of();
  }
}
