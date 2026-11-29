package datadog.trace.api.civisibility.coverage;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;

/**
 * The probe arrays of one thread, and the owner of the code the thread runs: the innermost window
 * open on the thread; with none open, the owner of the task the thread runs, taken when the task
 * was submitted (see {@link TaskOwner}); with no such task, the open window of the test whose trace
 * the thread's context is in, or else the window the thread was handed when it was created, while
 * that window is open; else Shared. A task whose window has closed runs as Shared. A new thread is
 * handed the window that owns the code of the thread that creates it, unless it is the worker
 * thread of a pool. While a scope whose context carries another test is active on a thread with a
 * window open, the owner is that test's window, or Shared once that window has closed.
 *
 * <p>With no window open, the thread looks up its owner again only after its context or its windows
 * change: when a scope becomes active or closes on it, when a task starts or ends on it, or when
 * its owner's window closes. A scope whose span is not valid, such as the no-op span that stops the
 * context from propagating, is not a change. The tracer does not tell scope listeners about a scope
 * without a span, or about a swap to no scope; after one, the thread keeps its owner until the next
 * change.
 *
 * <p>Only the thread stores into its arrays. A method takes its array at entry and keeps it until
 * it returns, and what an array holds belongs to the owner it was handed out to: a method's lines
 * go to the owner of the code when the method started, or to Shared once that owner's window has
 * reported. When the owner changes, the thread moves what its arrays hold to their owners and hands
 * out new arrays to the code that starts from then on. The arrays handed out before are read again
 * at later changes, for the methods still running with them. Such an array is dropped after {@value
 * #IDLE_CHANGES} changes without a store into it, or {@value #IDLE_CHANGES_AFTER_LATE_STORE} once a
 * method stored into it after a change; a method that stores into a dropped array loses those
 * lines.
 *
 * <p>Code that runs inside a move on the moving thread, such as a mocking library's advice in the
 * JDK collections the move uses, does not change the owner. A method it starts takes the array
 * handed out for its class if the move has not reached it yet, and otherwise an array that nothing
 * reads: those hits are dropped, and counted. So are the hits of code that runs while the thread is
 * busy with other work of the recorder, such as registering these arrays.
 */
final class ThreadProbes {

  private static final int IDLE_CHANGES = 2;
  private static final int IDLE_CHANGES_AFTER_LATE_STORE = 64;

  /** Retired arrays beyond which a change of the owner for a scope also counts against them. */
  private static final int RETIRED_ARRAYS_KEPT_ACROSS_SCOPES = 256;

  private static final String ONE_PRIMARY_THREAD =
      "only the arrays of the one primary thread write ProbeRecorder.primaryThread, under their lock";

  /**
   * Held weakly: the recorder keeps a thread's probes after the thread dies, and a dead thread
   * still references its task, which can hold what a test waits to be collected. Null until the
   * thread attaches it, once these arrays are registered.
   */
  @Nullable private volatile WeakReference<Thread> thread;

  /** The id of the thread, by which the recorder finds these arrays. */
  final long threadId;

  /**
   * Whether the thread runs work of the recorder that JDK methods are part of. Methods that start
   * meanwhile, such as a mocking library's advice in those JDK methods, get an array that nothing
   * reads, so that they cannot start that work again. Set until the arrays are ready. Used by the
   * thread only.
   */
  @SuppressFBWarnings(
      value = "AT_STALE_THREAD_WRITE_OF_PRIMITIVE",
      justification = "read and written by the thread only")
  private boolean busy = true;

  /**
   * Whether the thread is finding the owner from its context. Probes in the code that the lookup
   * runs, such as a mocking library's advice in JDK classes, take arrays without a second lookup,
   * so that they cannot call the lookup again without end. Used by the thread only.
   */
  @SuppressFBWarnings(
      value = "AT_STALE_THREAD_WRITE_OF_PRIMITIVE",
      justification = "read and written by the thread only")
  private boolean findingOwner;

  /**
   * Whether the thread must look up its owner from its context before it next starts a method with
   * no window open. Set when the context or the windows change, by the thread or by the thread that
   * closes a window, and cleared by the thread when it looks up.
   */
  private volatile boolean ownerOutdated = true;

  /**
   * Whether the arrays are being moved to their owners. Guarded by this, so only the moving thread
   * sees it set.
   */
  private boolean moving;

  /**
   * Methods started inside a move, or while the thread was busy, that got an array nothing reads.
   * Written by the thread, read by others without its lock at exit.
   */
  @SuppressFBWarnings(
      value = "AT_NONATOMIC_OPERATIONS_ON_SHARED_VARIABLE",
      justification = "written by the thread only; a count read at exit can miss the last entries")
  private long droppedEntries;

  /**
   * Methods started with no window open, when {@link ProbeRecorder#COUNTING_ENTRIES}. Written by
   * the thread, read without the lock at exit.
   */
  @SuppressFBWarnings(
      value = "AT_NONATOMIC_OPERATIONS_ON_SHARED_VARIABLE",
      justification = "written by the thread only; a count read at exit can miss the last entries")
  private long noWindowEntries;

  /**
   * Methods started with no window open, when {@link ProbeRecorder#COUNTING_ENTRIES}, under an
   * owner that a lookup from the context would have changed. Written by the thread, read without
   * the lock at exit.
   */
  @SuppressFBWarnings(
      value = "AT_NONATOMIC_OPERATIONS_ON_SHARED_VARIABLE",
      justification = "written by the thread only; a count read at exit can miss the last entries")
  private long staleOwnerEntries;

  /**
   * The arrays handed out since the last change, by class id. The thread reads it without the lock:
   * an entry it reads after another thread cleared it is an array that is read again at the next
   * changes.
   */
  @SuppressFBWarnings(
      value = "IS2_INCONSISTENT_SYNC",
      justification = "method entry reads it without the lock, which a stale table only delays")
  private boolean[][] table = new boolean[16][];

  private boolean primary;

  /** The owner of the code the thread runs, or null for Shared. Written under the lock. */
  @Nullable private volatile CoverageWindow owner;

  /** The innermost window open on the thread. Written under the lock. */
  @Nullable private volatile CoverageWindow innermost;

  /** The window the thread was handed when it was created, until it closes. Used by the thread. */
  @Nullable private CoverageWindow handed;

  /**
   * The owner of the task the thread runs, taken when the task was submitted, or null while the
   * thread runs no task that has one. Used by the thread.
   */
  @Nullable private TaskOwner task;

  /**
   * Whether the owner comes from the context of the active scope rather than from the innermost
   * window. Written under the lock, read by the thread without it when a scope starts or ends.
   */
  private volatile boolean ownerFromScope;

  // guarded by this: the arrays handed out since the last change
  private int[] handedClassIds = new int[16];
  private boolean[][] handedArrays = new boolean[16][];
  private int handedCount;

  // guarded by this: arrays handed out before the last change that can still be stored into
  private int[] retiredClassIds = new int[16];
  private boolean[][] retiredArrays = new boolean[16][];
  private CoverageWindow[] retiredOwners = new CoverageWindow[16];
  private int[] retiredIdleChanges = new int[16];
  private boolean[] retiredStoredLate = new boolean[16];
  private int retiredCount;

  /** New arrays of a thread, busy until the thread calls {@link #exit}. */
  ThreadProbes(long threadId) {
    this.threadId = threadId;
  }

  /** Called by the thread once these arrays are registered, while it is busy. */
  void attach(Thread thread, @Nullable CoverageWindow handed) {
    this.handed = handed;
    this.thread = new WeakReference<>(thread);
  }

  /** Whether {@link #attach} completed. */
  boolean isAttached() {
    return thread != null;
  }

  /** Whether the thread is alive. A thread that was collected is not; one registering is. */
  boolean isThreadAlive() {
    WeakReference<Thread> reference = thread;
    if (reference == null) {
      return true;
    }
    Thread current = reference.get();
    return current != null && current.isAlive();
  }

  /**
   * Marks the thread busy with work of the recorder. Called by the thread.
   *
   * @return whether it already was, to pass to {@link #exit}
   */
  boolean enter() {
    boolean wasBusy = busy;
    busy = true;
    return wasBusy;
  }

  /** Ends work of the recorder that {@link #enter} returned {@code wasBusy} for. */
  void exit(boolean wasBusy) {
    busy = wasBusy;
  }

  boolean isBusy() {
    return busy;
  }

  /**
   * The owner of the code the thread runs now, or null for Shared. With no window open, the owner
   * follows the context only when the thread next takes an array after a change; this reads it as
   * it is now. Called by the thread.
   */
  @Nullable
  CoverageWindow currentOwner() {
    return innermost != null ? owner : ownerWithNoWindow();
  }

  /**
   * The window that owns a task the thread submits now, or null for Shared: what owns the code the
   * thread runs, as the thread's next method would find it. Called by the thread.
   */
  @Nullable
  CoverageWindow ownerForSubmission() {
    if (innermost != null) {
      return owner;
    }
    if (task == null && !ownerOutdated) {
      CoverageWindow kept = owner;
      return kept != null && !kept.isClosed() ? kept : null;
    }
    return ownerWithNoWindow();
  }

  /**
   * A task starts on the thread. With no window open, its code belongs to {@code taskOwner}. Called
   * by the thread.
   *
   * @return the owner of the task that was running, to pass to {@link #endTask}
   */
  @Nullable
  TaskOwner startTask(TaskOwner taskOwner) {
    TaskOwner previous = task;
    task = taskOwner;
    ownerOutdated = true;
    return previous;
  }

  /** The task that {@link #startTask} returned {@code previous} for ends. Called by the thread. */
  void endTask(@Nullable TaskOwner previous) {
    task = previous;
    ownerOutdated = true;
  }

  /**
   * The thread's array for a class. Called by the thread at method entry. Until the busy check, and
   * outside the owner lookup and moves, only bytecode and native methods run: a JDK method could
   * run probed code, which would call this again.
   */
  boolean[] take(int classId) {
    if (busy) {
      droppedEntries++;
      return ProbeRecorder.PROBES[classId];
    }
    if (innermost == null && !findingOwner) {
      if (ProbeRecorder.COUNTING_ENTRIES) {
        countNoWindowEntry();
      }
      if (ownerOutdated) {
        findOwner();
      }
    }
    boolean[][] handedOut = table;
    if (classId < handedOut.length) {
      boolean[] probes = handedOut[classId];
      if (probes != null) {
        return probes;
      }
    }
    ProbeCatchUp.runPending(this);
    return handOut(classId);
  }

  /**
   * With no window open on the thread, makes the owner follow the context. Code that this runs
   * takes the arrays of the owner from before.
   */
  private void findOwner() {
    findingOwner = true;
    try {
      // cleared first, so that a change during the lookup makes the next method look up again
      ownerOutdated = false;
      CoverageWindow window = ownerWithNoWindow();
      if (window != owner) {
        followContext(window);
        if (owner != null) {
          ProbeRecorder.keepCreatorEntry();
        }
      }
    } catch (Throwable e) {
      ownerOutdated = true;
      throw e;
    } finally {
      findingOwner = false;
    }
  }

  /**
   * Counts a method started with no window open, and whether the owner the thread keeps differs
   * from the one a lookup finds now. A window that is closing still owns the code until it tells
   * the thread, which is not counted.
   */
  private void countNoWindowEntry() {
    noWindowEntries++;
    if (ownerOutdated) {
      return;
    }
    findingOwner = true;
    try {
      CoverageWindow kept = owner;
      if (ownerWithNoWindow() != kept && (kept == null || !kept.isClosed())) {
        staleOwnerEntries++;
      }
    } finally {
      findingOwner = false;
    }
  }

  /**
   * With no window open on the thread: the window of the task it runs while that window is open, or
   * null for Shared; with no such task, the open window of the test whose trace the thread's
   * context is in, or else the window the thread was handed, while it is open.
   */
  @Nullable
  private CoverageWindow ownerWithNoWindow() {
    TaskOwner running = task;
    if (running != null) {
      return running.window();
    }
    CoverageWindow window = ProbeRecorder.contextWindow();
    return window != null ? window : handedWindow();
  }

  /** The window the thread was handed when it was created, while it takes other threads. */
  @Nullable
  private CoverageWindow handedWindow() {
    CoverageWindow window = handed;
    if (window != null && !window.takesOtherThreads()) {
      handed = window = null;
    }
    return window;
  }

  /** Allocates the thread's array for a class, if it has none since the last change. */
  private synchronized boolean[] handOut(int classId) {
    if (moving) {
      // code the move runs: handing out would change the lists being moved
      droppedEntries++;
      return ProbeRecorder.PROBES[classId];
    }
    // no JDK method that has a body runs until the array is handed out: see take
    boolean[][] handedOut = table;
    if (classId >= handedOut.length) {
      int length = handedOut.length * 2;
      boolean[][] grown = new boolean[length > classId ? length : classId + 1][];
      System.arraycopy(handedOut, 0, grown, 0, handedOut.length);
      handedOut = grown;
      table = handedOut;
    }
    boolean[] probes = handedOut[classId];
    if (probes == null) {
      probes = ProbeRecorder.newProbes(classId);
      handedOut[classId] = probes;
      if (handedCount == handedArrays.length) {
        int[] classIds = new int[handedCount * 2];
        System.arraycopy(handedClassIds, 0, classIds, 0, handedCount);
        handedClassIds = classIds;
        boolean[][] arrays = new boolean[handedCount * 2][];
        System.arraycopy(handedArrays, 0, arrays, 0, handedCount);
        handedArrays = arrays;
      }
      handedClassIds[handedCount] = classId;
      handedArrays[handedCount++] = probes;
    }
    return probes;
  }

  /** Makes {@code primaryTable} the thread's table. Called by the thread. */
  @SuppressFBWarnings(
      value = "SSD_DO_NOT_USE_INSTANCE_LOCK_ON_SHARED_STATIC_DATA",
      justification = ONE_PRIMARY_THREAD)
  synchronized void usePrimaryTable(boolean[][] primaryTable) {
    for (int i = 0; i < handedCount; i++) {
      primaryTable[handedClassIds[i]] = handedArrays[i];
    }
    table = primaryTable;
    primary = true;
    if (innermost != null) {
      ProbeRecorder.primaryThread = Thread.currentThread();
    }
  }

  boolean isPrimary() {
    return primary;
  }

  long droppedEntries() {
    return droppedEntries;
  }

  long noWindowEntries() {
    return noWindowEntries;
  }

  long staleOwnerEntries() {
    return staleOwnerEntries;
  }

  /**
   * The context of the thread changed: the next method that starts with no window open looks up the
   * owner again. Called by the thread.
   */
  void contextChanged() {
    ownerOutdated = true;
  }

  /** Whether a window is open on the thread. Called by the thread. */
  boolean hasOpenWindow() {
    return innermost != null;
  }

  /** Whether {@code window} is the innermost window open on the thread. Called by the thread. */
  boolean isInnermost(CoverageWindow window) {
    return innermost == window;
  }

  /** The innermost window open on the thread, if any. Called by the thread. */
  @Nullable
  CoverageWindow innermostWindow() {
    return innermost;
  }

  /**
   * A scope became active on the thread, and its context carries the test whose coverage store is
   * {@code window}. While a window is open on the thread, the code the scope runs belongs to {@code
   * window} if it is open, and to Shared once it has closed. Called by the thread.
   */
  void scopeActivated(CoverageWindow window) {
    if (window == innermost && window == owner && !ownerFromScope) {
      return;
    }
    followScope(window);
  }

  private synchronized void followScope(CoverageWindow window) {
    CoverageWindow current = innermost;
    if (current == null || moving) {
      // take() follows the context; code the move runs keeps the owner
      return;
    }
    CoverageWindow next;
    if (window == current) {
      next = current;
    } else if (window.addOtherThread(this)) {
      next = window;
    } else {
      // the test's window closed
      next = null;
    }
    if (next != owner) {
      changeScopeOwner(next);
    }
    ownerFromScope = next != current;
  }

  /**
   * The active scope of the thread closed: the innermost window owns the code again, until a scope
   * that becomes active says otherwise. Called by the thread.
   */
  void scopeClosed() {
    if (ownerFromScope) {
      endScopeOwner();
    }
  }

  private synchronized void endScopeOwner() {
    if (!ownerFromScope || moving) {
      return;
    }
    ownerFromScope = false;
    CoverageWindow current = innermost;
    if (current != owner) {
      changeScopeOwner(current);
    }
  }

  private synchronized void followContext(@Nullable CoverageWindow window) {
    if (innermost != null || window == owner) {
      return;
    }
    if (moving) {
      // code the move runs keeps the owner; the thread looks up again after the move
      ownerOutdated = true;
      return;
    }
    if (window != null && !window.addOtherThread(this)) {
      // it closed meanwhile, which can leave the handed window as the owner
      ownerOutdated = true;
      if (owner == null) {
        return;
      }
      window = null;
    }
    changeOwner(window);
  }

  /**
   * A window opens on this thread. Called by the thread.
   *
   * @return the window that was innermost
   */
  @Nullable
  @SuppressFBWarnings(
      value = "SSD_DO_NOT_USE_INSTANCE_LOCK_ON_SHARED_STATIC_DATA",
      justification = ONE_PRIMARY_THREAD)
  synchronized CoverageWindow open(CoverageWindow window) {
    CoverageWindow outer = innermost;
    changeOwner(window);
    innermost = window;
    ownerFromScope = false;
    if (primary) {
      ProbeRecorder.primaryThread = Thread.currentThread();
    }
    return outer;
  }

  /**
   * The innermost window of this thread hands over to {@code window}: the code the thread runs from
   * now on belongs to {@code window}, and so does what it ran for {@code replaced}. Called by the
   * thread.
   *
   * @return {@code false} if {@code replaced} is not the innermost window
   */
  synchronized boolean replace(CoverageWindow replaced, CoverageWindow window) {
    if (innermost != replaced) {
      return false;
    }
    innermost = window;
    if (!ownerFromScope) {
      owner = window;
    }
    for (int i = 0; i < retiredCount; i++) {
      if (retiredOwners[i] == replaced) {
        retiredOwners[i] = window;
      }
    }
    return true;
  }

  /** A window that opened on this thread closes. */
  @SuppressFBWarnings(
      value = "SSD_DO_NOT_USE_INSTANCE_LOCK_ON_SHARED_STATIC_DATA",
      justification = ONE_PRIMARY_THREAD)
  synchronized void close(CoverageWindow window) {
    if (innermost != window) {
      // closed out of order: the thread's owner does not change
      return;
    }
    CoverageWindow next = window.outer();
    while (next != null && next.isClosed()) {
      next = next.outer();
    }
    changeOwner(next);
    // set before the thread can see no window open, which another thread's close makes it see
    ownerOutdated = true;
    innermost = next;
    ownerFromScope = false;
    if (primary && next == null) {
      ProbeRecorder.primaryThread = null;
    }
  }

  /** A window that this thread ran code for through its test's context closes. */
  synchronized void leave(CoverageWindow window) {
    if (owner == window) {
      ownerOutdated = true;
      changeOwner(null);
    }
  }

  /** Moves to Shared what the thread hit, unless an open window owns its code. */
  synchronized void flushShared() {
    CoverageWindow current = owner;
    if (current == null || current.isClosed()) {
      ownerOutdated = true;
      changeOwner(null);
    } else {
      moveRetiredHits();
    }
  }

  /** Moves what the thread hit to its owners. Called once the thread has died. */
  synchronized void flushDead() {
    moveRetiredHits();
    moveHandedHits();
    // nothing runs on the thread any more
    Arrays.fill(retiredArrays, 0, retiredCount, null);
    Arrays.fill(retiredOwners, 0, retiredCount, null);
    retiredCount = 0;
  }

  /** Holds the lock. */
  private void changeOwner(@Nullable CoverageWindow next) {
    moveRetiredHits();
    moveHandedHits();
    owner = next;
  }

  /**
   * Changes the owner for the code a scope runs. Unlike other changes, it does not count against
   * the arrays handed out before, which the methods that run around the scope keep storing into,
   * unless many of them wait to be read again. Holds the lock.
   */
  private void changeScopeOwner(@Nullable CoverageWindow next) {
    if (retiredCount > RETIRED_ARRAYS_KEPT_ACROSS_SCOPES) {
      moveRetiredHits();
    }
    moveHandedHits();
    owner = next;
  }

  /** Moves what the arrays handed out before the last change hold. Holds the lock. */
  private void moveRetiredHits() {
    boolean outerMove = moving;
    moving = true;
    try {
      moveRetiredHitsWhileMoving();
    } finally {
      moving = outerMove;
    }
  }

  private void moveRetiredHitsWhileMoving() {
    int kept = 0;
    for (int i = 0; i < retiredCount; i++) {
      int classId = retiredClassIds[i];
      boolean[] probes = retiredArrays[i];
      InstrumentedClass instrumentedClass = ProbeRecorder.CLASSES[classId];
      long[] hits = instrumentedClass.takeMethodHits(probes);
      if (hits != null) {
        CoverageWindow handedOutTo = retiredOwners[i];
        if (handedOutTo == null) {
          ProbeRecorder.addSharedHits(classId, hits);
        } else if (!handedOutTo.addHits(
            this,
            Collections.singletonList(
                new CoverageWindow.ClassHits(classId, instrumentedClass, hits)))) {
          // the window takes no more hits from this thread: the array's later hits are Shared's
          retiredOwners[i] = null;
        }
        retiredIdleChanges[i] = 0;
        retiredStoredLate[i] = true;
      } else {
        retiredIdleChanges[i]++;
      }
      int idleLimit = retiredStoredLate[i] ? IDLE_CHANGES_AFTER_LATE_STORE : IDLE_CHANGES;
      if (retiredIdleChanges[i] < idleLimit) {
        retiredClassIds[kept] = classId;
        retiredArrays[kept] = probes;
        retiredOwners[kept] = retiredOwners[i];
        retiredIdleChanges[kept] = retiredIdleChanges[i];
        retiredStoredLate[kept] = retiredStoredLate[i];
        kept++;
      }
    }
    Arrays.fill(retiredArrays, kept, retiredCount, null);
    Arrays.fill(retiredOwners, kept, retiredCount, null);
    retiredCount = kept;
  }

  /**
   * Moves what the arrays handed out since the last change hold to the owner, and makes code that
   * starts from now on take new arrays. Holds the lock.
   */
  private void moveHandedHits() {
    boolean outerMove = moving;
    moving = true;
    try {
      moveHandedHitsWhileMoving();
    } finally {
      moving = outerMove;
    }
  }

  private void moveHandedHitsWhileMoving() {
    CoverageWindow target = owner;
    List<CoverageWindow.ClassHits> windowHits = null;
    boolean[][] handedOut = table;
    for (int i = 0; i < handedCount; i++) {
      int classId = handedClassIds[i];
      boolean[] probes = handedArrays[i];
      InstrumentedClass instrumentedClass = ProbeRecorder.CLASSES[classId];
      long[] hits = instrumentedClass.takeMethodHits(probes);
      if (hits != null) {
        if (target == null) {
          ProbeRecorder.addSharedHits(classId, hits);
        } else {
          if (windowHits == null) {
            windowHits = new ArrayList<>(handedCount - i);
          }
          windowHits.add(new CoverageWindow.ClassHits(classId, instrumentedClass, hits));
        }
      }
      if (handedOut[classId] == probes) {
        handedOut[classId] = null;
      }
      retire(classId, probes, target);
      handedArrays[i] = null;
    }
    handedCount = 0;
    if (windowHits != null) {
      target.addHits(this, windowHits);
    }
  }

  private void retire(int classId, boolean[] probes, @Nullable CoverageWindow handedOutTo) {
    if (retiredCount == retiredArrays.length) {
      int length = retiredCount * 2;
      retiredClassIds = Arrays.copyOf(retiredClassIds, length);
      retiredArrays = Arrays.copyOf(retiredArrays, length);
      retiredOwners = Arrays.copyOf(retiredOwners, length);
      retiredIdleChanges = Arrays.copyOf(retiredIdleChanges, length);
      retiredStoredLate = Arrays.copyOf(retiredStoredLate, length);
    }
    retiredClassIds[retiredCount] = classId;
    retiredArrays[retiredCount] = probes;
    retiredOwners[retiredCount] = handedOutTo;
    retiredIdleChanges[retiredCount] = 0;
    retiredStoredLate[retiredCount] = false;
    retiredCount++;
  }
}
