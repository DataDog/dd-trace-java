package datadog.trace.bootstrap.instrumentation.api;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.internal.SerializingExecutor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** The summary tasks of the children a task forks past {@link LogicalTask#MAX_CHILDREN}. */
class LogicalTaskSummaryTest {
  private static final long TTL = SECONDS.toNanos(60);
  private static final long LRS = 42L;
  private static final int SUMMARY_ID = LogicalTask.MAX_CHILDREN + 2;
  private static final String REMOTE = "remote:grpc:UNARY:pkg.Service/Method";
  // LogicalTaskSink.OUTSTANDING_WINDOW; a literal so that the tests state the wire value
  private static final byte WINDOW = 16;
  // LogicalTaskSink.BUDGET_EXHAUSTED: on an empty event, the mark of dropped windows (with WINDOW)
  // or of dropped runs
  private static final byte DROPPED = 4;
  private static final int TASK_TYPE = 3;
  private static final int FLAGS = 8;
  private static final int START = 6;
  private static final int END = 7;

  private final RecordingLogicalTaskSink sink = new RecordingLogicalTaskSink();

  private LogicalTraceState trace(int budget) {
    return new LogicalTraceState(sink, LRS, System.nanoTime() + TTL, budget, 10L);
  }

  private static void fillTheCap(LogicalTask parent) {
    for (int i = 0; i < LogicalTask.MAX_CHILDREN; i++) {
      LogicalTask.pendingChild(parent, 0L).resolve("child");
    }
  }

  /** Fills {@code parent}'s child cap, then forks {@code extra} more children past it. */
  private static List<LogicalTask> pastTheCap(LogicalTask parent, int extra) {
    fillTheCap(parent);
    List<LogicalTask> members = new ArrayList<>();
    for (int i = 0; i < extra; i++) {
      LogicalTask member = LogicalTask.pendingChild(parent, 0L);
      member.resolve("child");
      members.add(member);
    }
    return members;
  }

  private static LogicalTask remoteCall(LogicalTask parent, long forkTicks) {
    LogicalTask call = LogicalTask.pendingChild(parent, forkTicks);
    call.describeRemoteCall(REMOTE);
    return call;
  }

  private List<Object[]> eventsOf(int taskId, boolean windows) {
    List<Object[]> out = new ArrayList<>();
    for (Object[] event : sink.tasks) {
      boolean isWindow = (((Byte) event[FLAGS]) & WINDOW) != 0;
      if ((int) event[2] == taskId && isWindow == windows) {
        out.add(event);
      }
    }
    return out;
  }

  /** The window events of {@code taskId} that have a length: all but the marks. */
  private List<Object[]> windowsOf(int taskId) {
    List<Object[]> out = new ArrayList<>();
    for (Object[] event : eventsOf(taskId, true)) {
      if ((((Byte) event[FLAGS]) & DROPPED) == 0) {
        out.add(event);
      }
    }
    return out;
  }

  /** The starts of the marks of dropped windows of {@code taskId}, in the order written. */
  private List<Long> marksOf(int taskId) {
    List<Long> out = new ArrayList<>();
    for (Object[] event : eventsOf(taskId, true)) {
      if ((((Byte) event[FLAGS]) & DROPPED) != 0) {
        assertEquals(event[START], event[END], "a mark has no length");
        out.add((long) event[START]);
      }
    }
    return out;
  }

  /** The starts of the marks of dropped runs of {@code taskId}, in the order written. */
  private List<Long> busyMarksOf(int taskId) {
    List<Long> out = new ArrayList<>();
    for (Object[] event : eventsOf(taskId, false)) {
      if ((((Byte) event[FLAGS]) & DROPPED) != 0) {
        assertEquals(DROPPED, (byte) event[FLAGS], "a mark of dropped runs carries no other flag");
        assertEquals(event[START], event[END], "a mark has no length");
        out.add((long) event[START]);
      }
    }
    return out;
  }

  /** The busy segments of {@code taskId}, end markers included, without the marks. */
  private List<Object[]> busyOf(int taskId) {
    List<Object[]> out = new ArrayList<>();
    for (Object[] event : eventsOf(taskId, false)) {
      if ((((Byte) event[FLAGS]) & DROPPED) == 0) {
        out.add(event);
      }
    }
    return out;
  }

  /** The threads that wrote the window events of {@code taskId}, marks included. */
  private List<String> windowThreads(int taskId) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < sink.tasks.size(); i++) {
      Object[] event = sink.tasks.get(i);
      if ((int) event[2] == taskId && (((Byte) event[FLAGS]) & WINDOW) != 0) {
        out.add(sink.taskThreads.get(i));
      }
    }
    return out;
  }

  /** The threads that wrote an empty busy segment of {@code taskId} at {@code tick}. */
  private List<String> markersAt(int taskId, long tick) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < sink.tasks.size(); i++) {
      Object[] event = sink.tasks.get(i);
      if ((int) event[2] == taskId
          && (((Byte) event[FLAGS]) & (WINDOW | DROPPED)) == 0
          && (long) event[START] == tick
          && (long) event[END] == tick) {
        out.add(sink.taskThreads.get(i));
      }
    }
    return out;
  }

  private List<Integer> summaryIds() {
    List<Integer> ids = new ArrayList<>();
    for (Object[] event : sink.tasks) {
      if (((String) event[TASK_TYPE]).startsWith(LogicalTasks.SUMMARY_PREFIX)
          && !ids.contains((Integer) event[2])) {
        ids.add((Integer) event[2]);
      }
    }
    return ids;
  }

  /** Runs {@code run} on a pool thread named {@code member-N}, returning when it is done. */
  private static void onWorker(ExecutorService pool, Runnable run) throws Exception {
    Future<?> done = pool.submit(run);
    done.get();
  }

  private static ExecutorService workers() {
    return Executors.newFixedThreadPool(
        4,
        r -> {
          Thread t = new Thread(r);
          t.setName("member-" + t.getId());
          return t;
        });
  }

  @Test
  void remoteFanOutFinishingEarlyEndsItsSummaryAtTheLastMemberAndWindowsAreTheirUnion()
      throws Exception {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    boolean[] expected = new boolean[3000];
    List<LogicalTask> calls = new ArrayList<>();
    List<long[]> runs = new ArrayList<>();
    long lastEnd = 0;
    for (int i = 0; i < 300; i++) {
      // two clusters of calls with a gap between them, all done well before the root ends
      boolean first = i < 150;
      long fork = first ? 1000 + i : 1300 + (i - 150);
      long runStart = first ? 1100 + i % 10 : 1400 + i % 20;
      calls.add(remoteCall(root, fork));
      runs.add(new long[] {runStart, runStart + 5});
      lastEnd = Math.max(lastEnd, runStart + 5);
      for (long t = fork; t < runStart; t++) {
        expected[(int) t] = true;
      }
    }
    ExecutorService pool = workers();
    try {
      for (int i = 0; i < calls.size(); i++) {
        LogicalTask call = calls.get(i);
        long[] run = runs.get(i);
        onWorker(pool, () -> call.emitSegment(5L, run[0], run[1]));
      }
    } finally {
      pool.shutdownNow();
    }
    root.emitSegment(5L, 500L, 5000L);
    int before = sink.tasks.size();

    assertTrue(state.emitRoot(7L, "root.op", 0, 5000L));

    assertEquals(before + 1, sink.tasks.size(), "the trace end writes the anchor, no summary");
    assertEquals(Collections.singletonList(SUMMARY_ID), summaryIds());
    List<Object[]> busy = eventsOf(SUMMARY_ID, false);
    assertEquals(300, busy.size(), "one segment per member run");
    long summaryLastEnd = 0;
    for (Object[] event : busy) {
      summaryLastEnd = Math.max(summaryLastEnd, (long) event[END]);
    }
    assertEquals(lastEnd, summaryLastEnd, "the summary ends when its last member does");
    assertTrue(summaryLastEnd < 5000L, "not at the trace end");
    boolean[] union = new boolean[3000];
    for (Object[] window : eventsOf(SUMMARY_ID, true)) {
      assertEquals("summary:300:" + REMOTE, window[TASK_TYPE]);
      for (long t = (long) window[START]; t < (long) window[END]; t++) {
        assertFalse(union[(int) t], "windows do not overlap: tick " + t);
        union[(int) t] = true;
      }
    }
    assertArrayEquals(expected, union, "the windows are exactly the union of the members'");
    assertEquals(
        2, eventsOf(SUMMARY_ID, true).size(), "one window per stretch of outstanding time");
    assertFalse(union[1200], "no member outstanding between the clusters");
  }

  @Test
  void noSegmentOfASummaryIsOnTheRootsThreadUnlessAMemberRanThere() throws Exception {
    LogicalTraceState state = trace(10_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 4);
    LogicalTask call = remoteCall(state.rootTask(), 900L);
    ExecutorService pool = workers();
    try {
      for (int i = 0; i < 3; i++) {
        LogicalTask member = members.get(i);
        long start = 1000L + 10 * i;
        onWorker(pool, () -> member.emitSegment(5L, start, start + 5));
      }
      onWorker(pool, () -> call.emitSegment(5L, 1100L, 1110L));
    } finally {
      pool.shutdownNow();
    }
    state.rootTask().emitSegment(5L, 100L, 5000L); // the root's own work, on this thread
    state.emitRoot(7L, "root.op", 0, 5000L);

    String rootThread = Thread.currentThread().getName();
    int onRootThread = 0;
    for (int i = 0; i < sink.tasks.size(); i++) {
      if ((int) sink.tasks.get(i)[2] >= SUMMARY_ID && sink.taskThreads.get(i).equals(rootThread)) {
        onRootThread++;
      }
    }
    assertEquals(0, onRootThread, "a summary segment is written by the thread that ran a member");

    members.get(3).emitSegment(5L, 2000L, 2010L); // now a member really runs on this thread

    int summaryOnRoot = 0;
    for (int i = 0; i < sink.tasks.size(); i++) {
      if ((int) sink.tasks.get(i)[2] >= SUMMARY_ID && sink.taskThreads.get(i).equals(rootThread)) {
        summaryOnRoot++;
      }
    }
    assertEquals(1, summaryOnRoot, "exactly that run");
  }

  @Test
  void remoteAndLocalChildrenPastTheCapShareNoSummary() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    List<LogicalTask> calls = new ArrayList<>();
    List<LogicalTask> locals = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      calls.add(remoteCall(root, 1000L + i));
      if (i < 4) {
        LogicalTask local = LogicalTask.pendingChild(root, 0L);
        local.resolve("child");
        locals.add(local);
      }
    }
    for (int i = 0; i < 5; i++) {
      calls.get(i).emitSegment(5L, 1100L + i, 1105L + i);
      if (i < 4) {
        locals.get(i).emitSegment(5L, 1200L + i, 1205L + i);
      }
    }
    state.emitRoot(7L, "root.op", 0, 5000L);

    int remoteId = calls.get(0).id();
    int localId = locals.get(0).id();
    assertNotEquals(remoteId, localId);
    assertEquals(remoteId, calls.get(4).id());
    assertEquals(localId, locals.get(3).id());
    int forks = 0;
    for (long[] edge : sink.edges) {
      if (edge[1] == root.id() && edge[3] == LogicalTaskSink.FORK && edge[2] >= SUMMARY_ID) {
        forks++;
      }
    }
    assertEquals(2, forks, "one FORK per summary");
    for (Object[] event : eventsOf(remoteId, false)) {
      assertEquals("summary:5:" + REMOTE, event[TASK_TYPE]);
    }
    for (Object[] event : sink.tasks) {
      if ((int) event[2] == localId) {
        assertEquals("summary:4:child", event[TASK_TYPE], "typed by its members, not remote");
        assertEquals(0, ((Byte) event[FLAGS]) & WINDOW, "a local summary has no windows");
      }
    }
    assertEquals(4, eventsOf(localId, false).size());
    assertEquals(5, eventsOf(remoteId, false).size());
    assertFalse(eventsOf(remoteId, true).isEmpty());
    assertTrue(eventsOf(localId, true).isEmpty());
    assertEquals(0, eventsOf(remoteId, true).stream().filter(e -> (long) e[START] < 1000L).count());
  }

  @Test
  void aWindowAddsOnlyWhatEarlierWindowsDoNotCoverAndTouchingPartsShareOneEvent() {
    LogicalTraceState state = trace(10_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask first = remoteCall(root, 100L);
    LogicalTask nested = remoteCall(root, 120L);
    LogicalTask beyond = remoteCall(root, 150L);
    LogicalTask apart = remoteCall(root, 400L);
    first.emitSegment(5L, 200L, 210L); // window [100, 200)
    nested.emitSegment(5L, 180L, 190L); // [120, 180) is inside it
    beyond.emitSegment(5L, 260L, 270L); // [150, 260): only [200, 260) is new
    apart.emitSegment(5L, 500L, 510L); // [400, 500)

    List<Object[]> windows = eventsOf(first.id(), true);

    assertEquals(2, windows.size(), "the nested window adds none, the touching one joins");
    assertEquals(100L, windows.get(0)[START]);
    assertEquals(260L, windows.get(0)[END]);
    assertEquals(400L, windows.get(1)[START]);
    assertEquals(500L, windows.get(1)[END]);
    assertEquals(0L, windows.get(0)[5], "a window has no ready time");
    assertEquals(4, eventsOf(first.id(), false).size(), "every run is a busy segment");
  }

  @Test
  void aMemberWindowEndsAtItsFirstRunOnly() {
    LogicalTraceState state = trace(10_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask call = remoteCall(root, 100L);

    call.emitSegment(5L, 200L, 210L);
    call.emitSegment(5L, 300L, 310L); // a later delivery: its gap is not credited as outstanding

    assertEquals(1, eventsOf(call.id(), true).size());
    assertEquals(2, eventsOf(call.id(), false).size());
  }

  @Test
  void windowsPastTheLimitAreDroppedNotMergedAndMarkedFromTheFirstOneDropped() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    int calls = LogicalTask.Summary.MAX_WINDOWS + 20;
    for (int i = 0; i < calls; i++) {
      remoteCall(root, 1000L + 10 * i).emitSegment(5L, 1005L + 10 * i, 1006L + 10 * i);
    }

    List<Object[]> windows = windowsOf(SUMMARY_ID);

    assertEquals(LogicalTask.Summary.MAX_WINDOWS, windows.size());
    for (int i = 0; i < windows.size(); i++) {
      assertEquals(1000L + 10 * i, windows.get(i)[START], "no window bridges a gap");
      assertEquals(1005L + 10 * i, windows.get(i)[END]);
    }
    assertEquals(
        Collections.singletonList(1000L + 10 * LogicalTask.Summary.MAX_WINDOWS),
        marksOf(SUMMARY_ID),
        "one mark, where the windows stop being complete");
    assertEquals(calls, eventsOf(SUMMARY_ID, false).size(), "busy segments have their own limit");
  }

  @Test
  void exactlyTheLimitOfSeparateStretchesIsWrittenWithoutAMark() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    for (int i = 0; i < LogicalTask.Summary.MAX_WINDOWS; i++) {
      remoteCall(root, 1000L + 10 * i).emitSegment(5L, 1005L + 10 * i, 1006L + 10 * i);
    }
    state.emitRoot(7L, "root.op", 0, 100_000L);

    assertEquals(LogicalTask.Summary.MAX_WINDOWS, windowsOf(SUMMARY_ID).size());
    assertTrue(marksOf(SUMMARY_ID).isEmpty(), "nothing was dropped");
  }

  @Test
  void callsOutstandingTogetherAreOneWindowWrittenByTheMemberWhoseWindowWasLast() throws Exception {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    int calls = 100; // the S12R shape: forked together, responses one after another
    List<LogicalTask> members = new ArrayList<>();
    for (int i = 0; i < calls; i++) {
      members.add(remoteCall(root, 1000L + i));
    }
    ExecutorService pool = workers();
    String[] lastThread = new String[1];
    try {
      for (int i = 0; i < calls; i++) {
        LogicalTask call = members.get(i);
        long start = 2000L + 10 * i;
        onWorker(
            pool,
            () -> {
              lastThread[0] = Thread.currentThread().getName();
              call.emitSegment(5L, start, start + 3);
            });
      }
    } finally {
      pool.shutdownNow();
    }

    List<Object[]> windows = eventsOf(SUMMARY_ID, true);
    assertEquals(1, windows.size(), "one stretch, not one event per response");
    assertEquals(1000L, windows.get(0)[START]);
    assertEquals(2000L + 10 * (calls - 1), windows.get(0)[END], "up to the last response");
    assertEquals(
        Collections.singletonList(lastThread[0]),
        windowThreads(SUMMARY_ID),
        "written by the member whose window was the last one outstanding");
    int before = sink.tasks.size();
    assertTrue(state.emitRoot(7L, "root.op", 0, 100_000L));
    assertEquals(before + 1, sink.tasks.size(), "the trace end writes only the anchor");
  }

  @Test
  void aWindowPendingWhileAMemberNeverRanIsWrittenAtTraceEnd() {
    LogicalTraceState state = trace(10_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask answered = remoteCall(root, 100L);
    remoteCall(root, 150L); // never answered
    answered.emitSegment(5L, 200L, 210L);
    assertTrue(eventsOf(SUMMARY_ID, true).isEmpty(), "pending while a call is outstanding");

    state.emitRoot(7L, "root.op", 0, 5000L);

    List<Object[]> windows = eventsOf(SUMMARY_ID, true);
    assertEquals(1, windows.size());
    assertEquals(100L, windows.get(0)[START]);
    assertEquals(200L, windows.get(0)[END]);
  }

  @Test
  void aWindowDroppedLaterThatStartsEarlierMovesTheMarkBack() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask early = remoteCall(root, 500L); // outstanding while the others answer
    int calls = LogicalTask.Summary.MAX_WINDOWS + 1;
    for (int i = 0; i < calls; i++) {
      remoteCall(root, 1000L + 10 * i).emitSegment(5L, 1005L + 10 * i, 1006L + 10 * i);
    }
    early.emitSegment(5L, 600L, 601L); // its window is dropped: the windows stop being complete
    remoteCall(root, 5000L).emitSegment(5L, 5005L, 5006L); // dropped too, but after the mark

    assertEquals(LogicalTask.Summary.MAX_WINDOWS, windowsOf(SUMMARY_ID).size());
    assertEquals(
        Arrays.asList(1000L + 10 * LogicalTask.Summary.MAX_WINDOWS, 500L), marksOf(SUMMARY_ID));
  }

  @Test
  void aWindowTheBudgetRefusesIsMarkedForFree() {
    LogicalTraceState state = trace(LogicalTask.MAX_CHILDREN + 8);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    List<LogicalTask> calls = new ArrayList<>();
    for (int i = 0; i < 10; i++) { // all join while the budget admits tasks
      calls.add(remoteCall(root, 1000L + 100 * i));
    }
    for (int i = 0; i < 10; i++) {
      calls.get(i).emitSegment(5L, 1050L + 100 * i, 1060L + 100 * i);
    }

    assertTrue(state.budgetExhausted());
    int written = windowsOf(SUMMARY_ID).size();
    assertTrue(written > 0 && written < 10, "the budget ran out among the calls: " + written);
    assertEquals(Collections.singletonList(1000L + 100 * written), marksOf(SUMMARY_ID));
  }

  @Test
  void busySegmentsPastTheLimitAreDropped() {
    LogicalTraceState state = trace(100_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 1);

    for (int i = 0; i < LogicalTask.Summary.MAX_BUSY + 30; i++) {
      members.get(0).emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }

    assertEquals(LogicalTask.Summary.MAX_BUSY, eventsOf(SUMMARY_ID, false).size());
  }

  @Test
  void runsDroppedPastTheBusyLimitOfARemoteSummaryAreMarkedFromTheEarliestStartDropped() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask call = remoteCall(root, 100L);
    for (int i = 0; i < LogicalTask.Summary.MAX_BUSY; i++) {
      call.emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }
    long after = 1000L + 10 * LogicalTask.Summary.MAX_BUSY;

    call.emitSegment(5L, after + 50, after + 60); // the first run dropped
    call.emitSegment(5L, after - 20, after + 70); // dropped later, but it started earlier
    call.emitSegment(5L, after + 100, after + 110); // dropped after the mark: no new one

    assertEquals(Arrays.asList(after + 50, after - 20), busyMarksOf(SUMMARY_ID));
    assertEquals(LogicalTask.Summary.MAX_BUSY, busyOf(SUMMARY_ID).size());
  }

  @Test
  void aRunTheBudgetRefusesIsMarkedForFreeButAMarkMovedBackSpendsBudget() {
    LogicalTraceState state = trace(LogicalTask.MAX_CHILDREN + 8);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask call = remoteCall(root, 100L);
    for (int i = 0; i < 20; i++) {
      call.emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }
    assertTrue(state.budgetExhausted());
    int written = busyOf(SUMMARY_ID).size();
    assertTrue(written > 0 && written < 20, "the budget ran out among the runs: " + written);

    call.emitSegment(5L, 500L, 505L); // dropped and earlier, but no budget is left to move the mark

    assertEquals(Collections.singletonList(1000L + 10 * written), busyMarksOf(SUMMARY_ID));
  }

  @Test
  void aMarkOfDroppedRunsMovesBackAtMostTheMarkerLimit() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask call = remoteCall(root, 100L);
    for (int i = 0; i < LogicalTask.Summary.MAX_BUSY; i++) {
      call.emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }
    for (int k = 0; k < LogicalTask.Summary.MAX_MARKERS + 3; k++) {
      call.emitSegment(5L, 50_000L - 10 * k, 50_001L - 10 * k); // each dropped, each earlier
    }

    List<Long> marks = busyMarksOf(SUMMARY_ID);
    assertEquals(LogicalTask.Summary.MAX_MARKERS, marks.size());
    assertEquals(50_000L - 10 * (LogicalTask.Summary.MAX_MARKERS - 1), marks.get(marks.size() - 1));
  }

  @Test
  void aMarkOfDroppedWindowsMovesBackAtMostTheMarkerLimit() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    for (int i = 0; i < LogicalTask.Summary.MAX_WINDOWS; i++) {
      remoteCall(root, 1000L + 10 * i).emitSegment(5L, 1005L + 10 * i, 1006L + 10 * i);
    }
    for (int k = 0; k < LogicalTask.Summary.MAX_MARKERS + 3; k++) {
      long fork = 50_000L - 10 * k; // each window dropped, each starting earlier
      remoteCall(root, fork).emitSegment(5L, fork + 5, fork + 6);
    }

    List<Long> marks = marksOf(SUMMARY_ID);
    assertEquals(LogicalTask.Summary.MAX_MARKERS, marks.size());
    assertEquals(50_000L - 10 * (LogicalTask.Summary.MAX_MARKERS - 1), marks.get(marks.size() - 1));
  }

  @Test
  void endMarkersOfMemberRunsStopAtTheLimitAndTheTraceEndKeepsTheLastEnd() throws Exception {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask call = remoteCall(root, 100L);
    for (int i = 0; i < LogicalTask.Summary.MAX_BUSY; i++) {
      call.emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }
    call.markRemoteClosed();
    long base = 1005L + 10 * LogicalTask.Summary.MAX_BUSY;
    int runs = LogicalTask.Summary.MAX_MARKERS + 3;
    ExecutorService pool = workers();
    String[] worker = new String[1];
    try {
      onWorker(
          pool,
          () -> {
            worker[0] = Thread.currentThread().getName();
            for (int k = 0; k < runs; k++) { // callbacks after the close, each ending last so far
              call.emitSegment(5L, base + 10 * k, base + 10 * k + 5);
            }
          });
    } finally {
      pool.shutdownNow();
    }

    for (int k = 0; k < runs; k++) {
      assertEquals(
          k < LogicalTask.Summary.MAX_MARKERS
              ? Collections.singletonList(worker[0])
              : Collections.<String>emptyList(),
          markersAt(SUMMARY_ID, base + 10 * k + 5),
          "end marker of run " + k);
    }
    state.emitRoot(7L, "root.op", 0, 100_000L);
    assertEquals(
        Collections.singletonList(Thread.currentThread().getName()),
        markersAt(SUMMARY_ID, base + 10 * (runs - 1) + 5),
        "past the limit the trace end writes the last end");
  }

  @Test
  void deliveriesOfSummarizedCallsAreSummarizedAndTheEventCountStaysBounded() {
    LogicalTraceState state = trace(1_000_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    int calls = 5000;
    for (int i = 0; i < calls; i++) {
      long fork = 1000L + 10L * i;
      LogicalTask call = remoteCall(root, fork);
      for (int d = 0; d < 2; d++) {
        LogicalTask delivery = LogicalTask.pendingChild(call, fork + 1 + d);
        delivery.describe(SerializingExecutor.class);
        assertEquals(SUMMARY_ID, delivery.id(), "a delivery runs as its call, the summary");
        delivery.emitSegment(5L, fork + 3 + d, fork + 4 + d);
      }
    }
    assertTrue(state.emitRoot(7L, "root.op", 0, 100_000L));

    int plainTyped = 0;
    for (Object[] event : sink.tasks) {
      if ((int) event[2] == SUMMARY_ID
          && !((String) event[TASK_TYPE]).startsWith(LogicalTasks.SUMMARY_PREFIX)) {
        plainTyped++;
      }
    }
    assertEquals(0, plainTyped, "no run of a summarized call is typed as a plain call");
    assertEquals(LogicalTask.Summary.MAX_BUSY, busyOf(SUMMARY_ID).size() - 1);
    assertEquals(1, busyMarksOf(SUMMARY_ID).size());
    assertEquals(LogicalTask.Summary.MAX_WINDOWS, windowsOf(SUMMARY_ID).size());
    assertEquals(1, marksOf(SUMMARY_ID).size());
    assertEquals(
        1 + LogicalTask.Summary.MAX_BUSY + 1 + 1 + LogicalTask.Summary.MAX_WINDOWS + 1,
        sink.tasks.size(),
        "anchor, busy segments, the last-end marker, the windows and the marks are all there is");
  }

  @Test
  void aDeliveryAsFirstRunEndsTheWindowOfItsCallOnceAtItsOwnReadyTime() {
    LogicalTraceState state = trace(10_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask call = remoteCall(root, 100L);
    LogicalTask delivery = LogicalTask.pendingChild(call, 150L); // handed to its executor at 150
    delivery.describe(SerializingExecutor.class);

    delivery.emitSegment(5L, 200L, 210L); // ran at 200 after 50 ticks in the executor's queue
    call.emitSegment(5L, 300L, 310L);

    List<Object[]> windows = eventsOf(SUMMARY_ID, true);
    assertEquals(1, windows.size(), "the call's window is taken once, not per run");
    assertEquals(100L, windows.get(0)[START]);
    assertEquals(150L, windows.get(0)[END], "the queue wait of the callback is not remote time");
    assertEquals(2, eventsOf(SUMMARY_ID, false).size());
  }

  @Test
  void lastEndOfASummaryPastTheBusyLimitIsTheLatestMemberEndWithNoExtraBusyTime() {
    LogicalTraceState state = trace(100_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 1);
    int runs = LogicalTask.Summary.MAX_BUSY + 88;
    for (int i = 0; i < runs; i++) {
      members.get(0).emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }
    state.emitRoot(7L, "root.op", 0, 100_000L);

    long lastEnd = 0;
    long busy = 0;
    for (Object[] event : eventsOf(SUMMARY_ID, false)) {
      lastEnd = Math.max(lastEnd, (long) event[END]);
      busy += (long) event[END] - (long) event[START];
    }
    assertEquals(1005L + 10 * (runs - 1), lastEnd, "the summary ends when its last member does");
    assertEquals(5L * LogicalTask.Summary.MAX_BUSY, busy, "dropped runs add no busy time");
    assertEquals(LogicalTask.Summary.MAX_BUSY + 1, eventsOf(SUMMARY_ID, false).size());
  }

  @Test
  void theLastEndPastTheBusyLimitIsWrittenByTheMemberRunThatEndsOnceEveryCallIsClosed()
      throws Exception {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask first = remoteCall(root, 100L);
    LogicalTask second = remoteCall(root, 100L);
    for (int i = 0; i < LogicalTask.Summary.MAX_BUSY; i++) {
      first.emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }
    long lastEnd = 1005L + 10 * LogicalTask.Summary.MAX_BUSY + 100;
    ExecutorService pool = workers();
    String[] worker = new String[1];
    try {
      onWorker(
          pool,
          () -> {
            first.markRemoteClosed();
            first.markRemoteClosed(); // a transport can report the close twice: it counts once
            LogicalTask delivery = LogicalTask.pendingChild(second, 200L);
            delivery.describe(SerializingExecutor.class);
            delivery.markRemoteClosed(); // a delivery is no call: it closes none
            first.emitSegment(5L, lastEnd - 200, lastEnd - 100); // dropped, second still open
            assertTrue(markersAt(SUMMARY_ID, lastEnd - 100).isEmpty(), "none while one is open");
            second.markRemoteClosed();
            worker[0] = Thread.currentThread().getName();
            second.emitSegment(5L, lastEnd - 50, lastEnd); // dropped, the last run
          });
    } finally {
      pool.shutdownNow();
    }

    assertEquals(
        Collections.singletonList(worker[0]),
        markersAt(SUMMARY_ID, lastEnd),
        "the end marker, written by the member run that ended last");
    int before = sink.tasks.size();
    state.emitRoot(7L, "root.op", 0, 100_000L);
    assertEquals(before + 1, sink.tasks.size(), "the trace end writes only the anchor");
  }

  @Test
  void aSummaryWithACallStillOpenGetsItsLastEndAtTraceEnd() {
    LogicalTraceState state = trace(100_000);
    LogicalTask root = state.rootTask();
    fillTheCap(root);
    LogicalTask closed = remoteCall(root, 100L);
    remoteCall(root, 100L); // never closed
    closed.markRemoteClosed();
    long lastEnd = 0;
    for (int i = 0; i < LogicalTask.Summary.MAX_BUSY + 5; i++) {
      lastEnd = 1005L + 10 * i;
      closed.emitSegment(5L, 1000L + 10 * i, lastEnd);
    }
    assertTrue(markersAt(SUMMARY_ID, lastEnd).isEmpty());

    state.emitRoot(7L, "root.op", 0, 100_000L);

    assertEquals(
        Collections.singletonList(Thread.currentThread().getName()),
        markersAt(SUMMARY_ID, lastEnd),
        "the trace end keeps the summary's end");
  }

  @Test
  void runsPastTheBusyLimitThatEndBeforeAWrittenEndAddNoMarker() {
    LogicalTraceState state = trace(100_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 1);
    for (int i = 0; i < LogicalTask.Summary.MAX_BUSY; i++) {
      members.get(0).emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }
    members.get(0).emitSegment(5L, 100L, 105L); // dropped, but ends before the segments written
    state.emitRoot(7L, "root.op", 0, 100_000L);

    assertEquals(LogicalTask.Summary.MAX_BUSY, eventsOf(SUMMARY_ID, false).size());
  }

  @Test
  void theFirstEventOfASummaryIsFreeAndLaterOnesSpendBudget() {
    LogicalTraceState state = trace(10_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 1);
    int before = state.budget.get();

    members.get(0).emitSegment(5L, 1000L, 1001L);
    assertEquals(before, state.budget.get(), "the first event gives the task its type");
    members.get(0).emitSegment(5L, 1002L, 1003L);

    assertEquals(before - 1, state.budget.get());
    assertEquals(2, eventsOf(SUMMARY_ID, false).size());
    assertFalse(state.budgetExhausted());
  }

  @Test
  void runsPastASpentBudgetAreDroppedAndFlagTheTrace() {
    LogicalTraceState state = trace(LogicalTask.MAX_CHILDREN + 3);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 1);

    for (int i = 0; i < 10; i++) {
      members.get(0).emitSegment(5L, 1000L + 10 * i, 1005L + 10 * i);
    }

    assertTrue(eventsOf(SUMMARY_ID, false).size() < 10);
    assertTrue(state.budgetExhausted());
  }

  @Test
  void eachParentPastTheCapHasItsOwnSummaryTask() {
    LogicalTraceState state = trace(10_000);
    LogicalTask first = LogicalTask.pendingChild(state.rootTask(), 0L);
    first.resolve("first");
    LogicalTask second = LogicalTask.pendingChild(state.rootTask(), 0L);
    second.resolve("second");
    LogicalTask firstMember = pastTheCap(first, 1).get(0);
    LogicalTask secondMember = pastTheCap(second, 1).get(0);
    firstMember.emitSegment(5L, 1000L, 1010L);
    secondMember.emitSegment(5L, 1020L, 1030L);

    state.emitRoot(7L, "root.op", 0, 5000L);

    assertNotEquals(firstMember.id(), secondMember.id());
    assertEquals(3, sink.tasks.size(), "two summary segments, then the anchor");
    assertEquals(firstMember.id(), sink.tasks.get(0)[2]);
    assertEquals("summary:1:child", sink.tasks.get(0)[TASK_TYPE]);
    assertEquals(secondMember.id(), sink.tasks.get(1)[2]);
  }

  @Test
  void memberCountOfTheTypeGrowsWithTheMembersThatJoined() {
    LogicalTraceState state = trace(10_000);
    List<LogicalTask> members = pastTheCap(state.rootTask(), 3);

    members.get(0).emitSegment(5L, 1000L, 1010L);
    LogicalTask.pendingChild(state.rootTask(), 0L).resolve("child");
    members.get(1).emitSegment(5L, 1020L, 1030L);

    assertEquals("summary:3:child", sink.tasks.get(0)[TASK_TYPE]);
    Set<String> types = new HashSet<>();
    for (Object[] event : sink.tasks) {
      types.add((String) event[TASK_TYPE]);
    }
    assertEquals(new HashSet<>(Arrays.asList("summary:3:child", "summary:4:child")), types);
  }

  @Test
  void membersThatNeverRanGetAnEmptySegmentAtTheirReadyTimeWhenTheTraceEnds() {
    LogicalTraceState state = trace(10_000);
    pastTheCap(state.rootTask(), 2);

    state.emitRoot(7L, "root.op", 0, 5000L);

    assertEquals(2, sink.tasks.size());
    Object[] summary = sink.tasks.get(0);
    assertEquals("summary:2:child", summary[TASK_TYPE]);
    assertEquals(summary[5], summary[START], "a task with an event is known to the analyzer");
    assertEquals(summary[5], summary[END]);
  }

  @Test
  void childPastTheCapRunsInlineWhenNoBudgetIsLeftForTheSummary() {
    LogicalTraceState state = trace(LogicalTask.MAX_CHILDREN + 1);

    LogicalTask member = pastTheCap(state.rootTask(), 1).get(0);

    assertTrue(member.isInline());
    assertTrue(state.budgetExhausted());
    state.emitRoot(7L, "root.op", 0, 5000L);
    assertEquals(1, sink.tasks.size(), "no summary task, only the anchor");
  }
}
