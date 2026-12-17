// Copyright 2026 Datadog, Inc.
package datadog.trace.agent.test;

import datadog.trace.api.EndpointTracker;
import datadog.trace.api.profiling.ProfilingContextAttribute;
import datadog.trace.api.profiling.ProfilingScope;
import datadog.trace.api.profiling.QueueTiming;
import datadog.trace.api.profiling.Timing;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.bootstrap.instrumentation.api.TaskWrapper;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TestProfilingContextIntegration implements ProfilingContextIntegration {
  private final AtomicInteger attachments = new AtomicInteger();
  private final AtomicInteger detachments = new AtomicInteger();
  private final AtomicInteger counter = new AtomicInteger();
  private final AtomicInteger parkEnterCalls = new AtomicInteger();
  private final AtomicInteger parkExitCalls = new AtomicInteger();
  private final ConcurrentMap<Thread, AtomicInteger> parkEnterCallsByThread =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<Thread, AtomicInteger> acceptedParkEnterCallsByThread =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<Thread, AtomicInteger> parkExitCallsByThread =
      new ConcurrentHashMap<>();
  private final Set<Thread> activeParkEntries = ConcurrentHashMap.newKeySet();
  private final AtomicLong lastParkBlocker = new AtomicLong();
  private final AtomicLong lastUnblockingSpanId = new AtomicLong();
  private final ConcurrentMap<Thread, AtomicLong> lastUnblockingSpanIdByThread =
      new ConcurrentHashMap<>();
  private final Set<Thread> parkExitThreads = ConcurrentHashMap.newKeySet();
  private final ConcurrentMap<Thread, StackTraceElement[]> lastParkExitStackByThread =
      new ConcurrentHashMap<>();
  private final BlockingDeque<Timing> closedTimings = new LinkedBlockingDeque<>();
  private final Logger logger = LoggerFactory.getLogger(TestProfilingContextIntegration.class);
  private volatile boolean acceptParkEntries = true;
  private volatile boolean unparkAttributionEnabled = true;
  private volatile boolean virtualParkEnabled = true;
  private final List<VirtualParkExit> virtualParkExits = new CopyOnWriteArrayList<>();

  @Override
  public void onAttach() {
    attachments.incrementAndGet();
  }

  @Override
  public void onDetach() {
    detachments.incrementAndGet();
  }

  public void clear() {
    attachments.set(0);
    detachments.set(0);
    parkEnterCalls.set(0);
    parkExitCalls.set(0);
    parkEnterCallsByThread.clear();
    acceptedParkEnterCallsByThread.clear();
    parkExitCallsByThread.clear();
    activeParkEntries.clear();
    lastParkBlocker.set(0);
    lastUnblockingSpanId.set(0);
    lastUnblockingSpanIdByThread.clear();
    parkExitThreads.clear();
    lastParkExitStackByThread.clear();
    acceptParkEntries = true;
    unparkAttributionEnabled = true;
    virtualParkEnabled = true;
    virtualParkExits.clear();
  }

  @Override
  public boolean parkEnter() {
    parkEnterCalls.incrementAndGet();
    parkEnterCallsByThread
        .computeIfAbsent(Thread.currentThread(), ignored -> new AtomicInteger())
        .incrementAndGet();
    boolean accepted = acceptParkEntries && activeParkEntries.add(Thread.currentThread());
    if (accepted) {
      acceptedParkEnterCallsByThread
          .computeIfAbsent(Thread.currentThread(), ignored -> new AtomicInteger())
          .incrementAndGet();
    }
    return accepted;
  }

  @Override
  public void parkExit(long blocker, long unblockingSpanId) {
    activeParkEntries.remove(Thread.currentThread());
    parkExitCalls.incrementAndGet();
    parkExitCallsByThread
        .computeIfAbsent(Thread.currentThread(), ignored -> new AtomicInteger())
        .incrementAndGet();
    lastParkBlocker.set(blocker);
    lastUnblockingSpanId.set(unblockingSpanId);
    if (unblockingSpanId != 0) {
      // Keyed by thread so assertions are immune to unrelated parks on background threads.
      lastUnblockingSpanIdByThread
          .computeIfAbsent(Thread.currentThread(), ignored -> new AtomicLong())
          .set(unblockingSpanId);
    }
    parkExitThreads.add(Thread.currentThread());
    lastParkExitStackByThread.put(Thread.currentThread(), new Throwable().getStackTrace());
  }

  @Override
  public boolean isVirtualParkEnabled() {
    return virtualParkEnabled;
  }

  @Override
  public boolean virtualParkExit(long elapsedNanos, long blocker, long unblockingSpanId) {
    virtualParkExits.add(
        new VirtualParkExit(
            Thread.currentThread(),
            elapsedNanos,
            blocker,
            unblockingSpanId,
            lockSupportMethod(new Throwable().getStackTrace())));
    return true;
  }

  private static String lockSupportMethod(StackTraceElement[] stack) {
    for (StackTraceElement frame : stack) {
      if (frame.getClassName().equals("java.util.concurrent.locks.LockSupport")) {
        return frame.getMethodName();
      }
    }
    return "";
  }

  public void setVirtualParkEnabled(boolean enabled) {
    this.virtualParkEnabled = enabled;
  }

  public List<VirtualParkExit> getVirtualParkExits() {
    return virtualParkExits;
  }

  /** A recorded {@link #virtualParkExit(long, long, long)} call. */
  public static final class VirtualParkExit {
    public final Thread thread;
    public final long elapsedNanos;
    public final long blocker;
    public final long unblockingSpanId;

    /** The {@code LockSupport} method whose advice reported the park. */
    public final String lockSupportMethod;

    VirtualParkExit(
        Thread thread,
        long elapsedNanos,
        long blocker,
        long unblockingSpanId,
        String lockSupportMethod) {
      this.lockSupportMethod = lockSupportMethod;
      this.thread = thread;
      this.elapsedNanos = elapsedNanos;
      this.blocker = blocker;
      this.unblockingSpanId = unblockingSpanId;
    }
  }

  @Override
  public boolean isUnparkAttributionEnabled() {
    return unparkAttributionEnabled;
  }

  @Override
  public String name() {
    return "test";
  }

  @Override
  public ProfilingContextAttribute createContextAttribute(String attribute) {
    return ProfilingContextAttribute.NoOp.INSTANCE;
  }

  @Override
  public ProfilingScope newScope() {
    return ProfilingScope.NO_OP;
  }

  @Override
  public void onRootSpanFinished(AgentSpan rootSpan, EndpointTracker tracker) {}

  @Override
  public EndpointTracker onRootSpanStarted(AgentSpan rootSpan) {
    return EndpointTracker.NO_OP;
  }

  @Override
  public Timing start(TimerType type) {
    if (type == TimerType.QUEUEING) {
      return new TestQueueTiming();
    }
    return Timing.NoOp.INSTANCE;
  }

  public AtomicInteger getAttachments() {
    return attachments;
  }

  public AtomicInteger getDetachments() {
    return detachments;
  }

  public AtomicInteger getCounter() {
    return counter;
  }

  public AtomicInteger getParkEnterCalls() {
    return parkEnterCalls;
  }

  public AtomicInteger getParkExitCalls() {
    return parkExitCalls;
  }

  public int getParkEnterCalls(Thread thread) {
    AtomicInteger calls = parkEnterCallsByThread.get(thread);
    return calls == null ? 0 : calls.get();
  }

  /** Stack of the latest {@link #parkExit} call on {@code thread}, or {@code null}. */
  public StackTraceElement[] getLastParkExitStack(Thread thread) {
    return lastParkExitStackByThread.get(thread);
  }

  public int getParkExitCalls(Thread thread) {
    AtomicInteger calls = parkExitCallsByThread.get(thread);
    return calls == null ? 0 : calls.get();
  }

  public int getAcceptedParkEnterCalls(Thread thread) {
    AtomicInteger calls = acceptedParkEnterCallsByThread.get(thread);
    return calls == null ? 0 : calls.get();
  }

  public AtomicLong getLastParkBlocker() {
    return lastParkBlocker;
  }

  public AtomicLong getLastUnblockingSpanId() {
    return lastUnblockingSpanId;
  }

  /** Returns the last non-zero unblocking span id drained by a park exit on {@code thread}. */
  public long getLastUnblockingSpanId(Thread thread) {
    AtomicLong spanId = lastUnblockingSpanIdByThread.get(thread);
    return spanId == null ? 0L : spanId.get();
  }

  public Set<Thread> getParkExitThreads() {
    return parkExitThreads;
  }

  public BlockingDeque<Timing> getClosedTimings() {
    return closedTimings;
  }

  public Logger getLogger() {
    return logger;
  }

  public void setAcceptParkEntries(boolean acceptParkEntries) {
    this.acceptParkEntries = acceptParkEntries;
  }

  public void setUnparkAttributionEnabled(boolean unparkAttributionEnabled) {
    this.unparkAttributionEnabled = unparkAttributionEnabled;
  }

  public boolean isBalanced() {
    return counter.get() == 0;
  }

  public class TestQueueTiming implements QueueTiming {

    private Class<?> task;
    private Class<?> scheduler;
    private Class<?> queue;
    private int queueLength;
    private final Thread origin;
    private final long start;

    public TestQueueTiming() {
      counter.incrementAndGet();
      origin = Thread.currentThread();
      start = System.currentTimeMillis();
    }

    @Override
    public void setTask(Object task) {
      this.task = TaskWrapper.getUnwrappedType(task);
    }

    @Override
    public void setScheduler(Class<?> scheduler) {
      this.scheduler = scheduler;
    }

    @Override
    public void setQueue(Class<?> queue) {
      this.queue = queue;
    }

    @Override
    public void setQueueLength(int queueLength) {
      this.queueLength = queueLength;
    }

    @Override
    public void report() {
      counter.decrementAndGet();
      AgentSpan span = AgentTracer.activeSpan();
      long activeSpanId = span == null ? 0 : span.getSpanId();
      long duration = System.currentTimeMillis() - start;
      logger.debug(
          "task {} with spanId={} migrated from {} to {} in {}ms, scheduled by {}",
          task.getSimpleName(),
          activeSpanId,
          origin.getName(),
          Thread.currentThread().getName(),
          duration,
          scheduler.getName());
      closedTimings.offer(this);
    }

    @Override
    public boolean sample() {
      return true;
    }

    public Class<?> getTask() {
      return task;
    }

    public Class<?> getScheduler() {
      return scheduler;
    }

    public Class<?> getQueue() {
      return queue;
    }

    public int getQueueLength() {
      return queueLength;
    }

    public Thread getOrigin() {
      return origin;
    }

    public long getStart() {
      return start;
    }

    @Override
    public String toString() {
      return task.getName();
    }
  }
}
