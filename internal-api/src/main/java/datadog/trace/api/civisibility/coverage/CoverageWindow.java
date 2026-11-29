package datadog.trace.api.civisibility.coverage;

import datadog.trace.api.DDTraceId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;

/**
 * The period during which probe hits are credited to one test.
 *
 * <p>A window opens on the thread that creates it and closes in {@link #close()}. While it is the
 * innermost window open on that thread, it owns the code the thread starts. It also owns the code
 * other threads start while they carry the context of the test whose coverage store it is, or a
 * context of that test's trace (see {@link #bindTrace}), and the code of tasks that code it owned
 * submitted (see {@link TaskOwner}), on threads with no window open. A thread moves what it hit to
 * the window when its owner changes (see {@link ThreadProbes}); closing the window ends what every
 * thread runs for it and collects what they moved. The window can stop taking the code of other
 * threads before it closes (see {@link #stopTakingOtherThreads}).
 */
public abstract class CoverageWindow {

  private final ThreadProbes threadProbes;
  @Nullable private final CoverageWindow outer;
  private volatile boolean closed;

  /** Whether what other threads move to the window goes to Shared. */
  private volatile boolean otherThreadsStopped;

  /** The id of the test's trace, once bound. */
  @Nullable private volatile DDTraceId traceId;

  private final Object lock = new Object();

  /**
   * Threads that ran code for the window through its test's context; null once it closed or stopped
   * taking other threads.
   */
  private List<ThreadProbes> otherThreads = new ArrayList<>(); // guarded by lock

  /** What threads moved to the window, one record per class; null once collected. */
  private List<ClassHits> hits = new ArrayList<>(); // guarded by lock

  /** The owner of the tasks that code the window owns submits, once one was submitted. */
  @Nullable private volatile TaskOwner taskOwner; // written under lock

  /**
   * The position in {@link #hits} of the record of each class, with linear probing: a slot holds
   * the class id plus one, or zero while it is free. At most half the slots are used. Guarded by
   * lock.
   */
  private int[] recordClassIds = new int[16];

  private int[] recordPositions = new int[16];

  protected CoverageWindow() {
    this(null);
  }

  /**
   * @param replaced a window whose code and hits this window takes over, such as the window of a
   *     test's preparation when the test starts; it is closed
   */
  protected CoverageWindow(@Nullable CoverageWindow replaced) {
    threadProbes = ProbeRecorder.threadProbes();
    if (replaced != null
        && replaced.threadProbes == threadProbes
        && threadProbes.replace(replaced, this)) {
      outer = replaced.outer;
    } else {
      outer = ProbeRecorder.openWindow(threadProbes, this);
    }
    if (replaced != null) {
      List<ClassHits> replacedHits = replaced.close();
      synchronized (lock) {
        merge(replacedHits);
      }
    }
  }

  @Nullable
  final CoverageWindow outer() {
    return outer;
  }

  public final boolean isClosed() {
    return closed;
  }

  /** Whether the code that other threads run for the window's test is credited to the window. */
  final boolean takesOtherThreads() {
    return !closed && !otherThreadsStopped;
  }

  /** Whether this is the innermost window open on its thread. Called by that thread. */
  final boolean isInnermost() {
    return threadProbes.isInnermost(this);
  }

  /**
   * Makes the window, while it is open, the owner of the code that runs under any span of its
   * test's trace, as under the test's own context. A span can be in the test's trace without the
   * test's span as its local root: an in-process server that the test calls through an instrumented
   * client runs its handler under a server span whose remote parent is the client's span.
   */
  protected final void bindTrace(DDTraceId testTraceId) {
    if (traceId == null && !closed) {
      traceId = testTraceId;
      ProbeRecorder.bindTrace(testTraceId, this);
      if (closed) {
        // closing may have read no id
        ProbeRecorder.unbindTrace(testTraceId, this);
      }
    }
  }

  /**
   * Registers a thread that runs code for this window through its test's context.
   *
   * @return {@code false} if the window is closed or stopped taking other threads
   */
  final boolean addOtherThread(ThreadProbes other) {
    synchronized (lock) {
      if (otherThreads == null) {
        return false;
      }
      if (!containsThread(otherThreads, other)) {
        otherThreads.add(other);
      }
      return true;
    }
  }

  /**
   * The owner of the tasks that code this window owns submits, or {@link TaskOwner#SHARED} once the
   * window has closed or stopped taking other threads. The window's one owner object loses the
   * window then.
   */
  final TaskOwner taskOwner() {
    TaskOwner owner = taskOwner;
    return owner != null ? owner : newTaskOwner();
  }

  private TaskOwner newTaskOwner() {
    synchronized (lock) {
      if (otherThreads == null) {
        // closed, or stopped taking other threads
        return TaskOwner.SHARED;
      }
      TaskOwner owner = taskOwner;
      if (owner == null) {
        owner = new TaskOwner(this);
        taskOwner = owner;
      }
      return owner;
    }
  }

  /**
   * Compares by identity rather than with {@code equals}, which a mocking library can advise with
   * code that takes probe arrays, under this window's lock.
   */
  private static boolean containsThread(List<ThreadProbes> threads, ThreadProbes threadProbes) {
    for (int i = 0, size = threads.size(); i < size; i++) {
      if (threads.get(i) == threadProbes) {
        return true;
      }
    }
    return false;
  }

  /**
   * Adds what the window's own thread hit for it. Once the window closed, the hits go to Shared.
   */
  final void addHits(List<ClassHits> moved) {
    addHits(threadProbes, moved);
  }

  /**
   * Adds what a thread hit for the window. The hits go to Shared once the window closed, and so do
   * those of another thread once the window stopped taking other threads.
   *
   * @param mover the thread whose arrays held the hits
   * @return {@code false} if the hits went to Shared
   */
  final boolean addHits(ThreadProbes mover, List<ClassHits> moved) {
    synchronized (lock) {
      if (hits != null && (mover == threadProbes || !otherThreadsStopped)) {
        merge(moved);
        return true;
      }
    }
    ProbeRecorder.addSharedHits(moved);
    return false;
  }

  /**
   * Adds each moved record to the record of its class. The first record of a class becomes the
   * window's: the threads that move hits hand over records that nothing else reads. Holds lock.
   */
  private void merge(List<ClassHits> moved) {
    for (int i = 0, count = moved.size(); i < count; i++) {
      merge(moved.get(i));
    }
  }

  private void merge(ClassHits moved) {
    int[] classIds = recordClassIds;
    int mask = classIds.length - 1;
    int key = moved.classId + 1;
    int index = spread(key) & mask;
    for (int slot = classIds[index]; slot != 0; slot = classIds[index]) {
      if (slot == key) {
        hits.get(recordPositions[index]).add(moved.probes);
        return;
      }
      index = (index + 1) & mask;
    }
    classIds[index] = key;
    recordPositions[index] = hits.size();
    hits.add(moved);
    if (hits.size() > classIds.length / 2) {
      growRecordTable();
    }
  }

  private void growRecordTable() {
    int length = recordClassIds.length * 2;
    int[] classIds = new int[length];
    int[] positions = new int[length];
    int mask = length - 1;
    for (int position = 0, count = hits.size(); position < count; position++) {
      int key = hits.get(position).classId + 1;
      int index = spread(key) & mask;
      while (classIds[index] != 0) {
        index = (index + 1) & mask;
      }
      classIds[index] = key;
      positions[index] = position;
    }
    recordClassIds = classIds;
    recordPositions = positions;
  }

  private static int spread(int key) {
    int hash = key * 0x9E3779B9;
    return hash ^ (hash >>> 16);
  }

  /**
   * Stops crediting the window with the code other threads run: they stop taking it as their owner,
   * and what they move to it from now on goes to Shared. What they hit until now stays. The
   * window's own thread is credited until the window closes.
   */
  protected final void stopTakingOtherThreads() {
    List<ThreadProbes> others;
    TaskOwner owner;
    synchronized (lock) {
      others = otherThreads;
      otherThreads = null;
      owner = taskOwner;
    }
    if (others == null) {
      // closed, or stopped before
      return;
    }
    if (owner != null) {
      owner.clear();
    }
    unbindTrace();
    for (ThreadProbes other : others) {
      other.leave(this);
    }
    otherThreadsStopped = true;
  }

  /**
   * Closes the window. Must be called once.
   *
   * @return the probes hit by the code the window owned, one entry per class
   */
  protected final List<ClassHits> close() {
    List<ThreadProbes> others;
    TaskOwner owner;
    synchronized (lock) {
      if (closed) {
        return Collections.emptyList();
      }
      closed = true;
      others = otherThreads;
      otherThreads = null;
      owner = taskOwner;
    }
    if (owner != null) {
      owner.clear();
    }
    unbindTrace();
    threadProbes.close(this);
    if (others != null) {
      for (ThreadProbes other : others) {
        other.leave(this);
      }
    }
    synchronized (lock) {
      List<ClassHits> collected = hits;
      hits = null;
      return collected;
    }
  }

  private void unbindTrace() {
    DDTraceId bound = traceId;
    if (bound != null) {
      ProbeRecorder.unbindTrace(bound, this);
    }
  }

  /** The probes one class had hit for a window. */
  public static final class ClassHits {
    public final int classId;
    public final InstrumentedClass instrumentedClass;
    public final long[] probes;

    ClassHits(int classId, InstrumentedClass instrumentedClass, long[] probes) {
      this.classId = classId;
      this.instrumentedClass = instrumentedClass;
      this.probes = probes;
    }

    /** Adds the hits of another record of the class. */
    void add(long[] other) {
      long[] words = probes;
      for (int word = 0; word < words.length && word < other.length; word++) {
        words[word] |= other[word];
      }
    }
  }
}
