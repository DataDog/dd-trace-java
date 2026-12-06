package com.datadoghq.profiler;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Loads {@link LogicalTaskBridge} next to a {@code JavaProfiler} stub in its own class loader, so
 * the bridge's per-JVM linkage state starts fresh in each test.
 */
class LogicalTaskBridgeTest {
  private static final String JAVA_PROFILER = "com.datadoghq.profiler.JavaProfiler";

  // pure-Java hooks: each call appends its arguments to a static log the test reads back
  private static final String LINKED_PROFILER =
      "package com.datadoghq.profiler;\n"
          + "public final class JavaProfiler {\n"
          + "  public static final java.util.List<String> CALLS = new java.util.ArrayList<>();\n"
          + "  void setCurrentTaskId(int id) {\n"
          + "    if (id < 0) throw new IllegalStateException(\"bad id\");\n"
          + "    if (id == 99) throw new OutOfMemoryError(\"vm\");\n"
          + "    CALLS.add(\"task \" + id);\n"
          + "  }\n"
          + "  void recordLogicalTask(long r, long s, int t, String type, String pool,\n"
          + "      long ready, long start, long end, byte flags) {\n"
          + "    CALLS.add(r + \"/\" + s + \"/\" + t + \"/\" + type + \"/\" + pool + \"/\"\n"
          + "        + ready + \"/\" + start + \"/\" + end + \"/\" + flags);\n"
          + "  }\n"
          + "  void recordLogicalEdge(long r, int from, int to, byte kind) {\n"
          + "    CALLS.add(r + \":\" + from + \"->\" + to + \"#\" + kind);\n"
          + "  }\n"
          + "  void suspendActiveRoot() { CALLS.add(\"suspend\"); }\n"
          + "  void resumeActiveRoot() { CALLS.add(\"resume\"); }\n"
          + "  void addCpaUnparkStatesRefused(long delta) { CALLS.add(\"refused \" + delta); }\n"
          + "}\n";

  // the first CPA hooks only, before the wait hooks
  private static final String WAITLESS_PROFILER =
      "package com.datadoghq.profiler;\n"
          + "public final class JavaProfiler {\n"
          + "  public static final java.util.List<String> CALLS = new java.util.ArrayList<>();\n"
          + "  void setCurrentTaskId(int id) { CALLS.add(\"task \" + id); }\n"
          + "  void recordLogicalTask(long r, long s, int t, String type, String pool,\n"
          + "      long ready, long start, long end, byte flags) {}\n"
          + "  void recordLogicalEdge(long r, int from, int to, byte kind) {}\n"
          + "  void suspendActiveRoot() { CALLS.add(\"suspend\"); }\n"
          + "}\n";

  // the CPA hooks plus the monitor-wait admission
  private static final String CPA_WAIT_PROFILER =
      WAITLESS_PROFILER.replace(
          "public final class JavaProfiler {\n",
          "public final class JavaProfiler {\n"
              + "  boolean setCpaWaitAdmission(java.util.function.IntPredicate admission) {\n"
              + "    CALLS.add(admission == null ? \"no admission\" : \"admits 5: \" + admission.test(5));\n"
              + "    return true;\n"
              + "  }\n");

  // every hook resolves, but setCurrentTaskId reaches a native that no library provides
  private static final String UNLINKED_NATIVE_PROFILER =
      "package com.datadoghq.profiler;\n"
          + "public final class JavaProfiler {\n"
          + "  public static final java.util.List<String> CALLS = new java.util.ArrayList<>();\n"
          + "  void setCurrentTaskId(int id) { setCurrentTaskId0(id); }\n"
          + "  void recordLogicalTask(long r, long s, int t, String type, String pool,\n"
          + "      long ready, long start, long end, byte flags) { CALLS.add(\"task\"); }\n"
          + "  void recordLogicalEdge(long r, int from, int to, byte kind) { CALLS.add(\"edge\"); }\n"
          + "  private static native void setCurrentTaskId0(int id);\n"
          + "}\n";

  // a hook with the wrong signature, as an unrelated older method of the same name would be
  private static final String MISMATCHED_PROFILER =
      "package com.datadoghq.profiler;\n"
          + "public final class JavaProfiler {\n"
          + "  void setCurrentTaskId(long id) {}\n"
          + "  void recordLogicalTask(long r, long s, int t, String type, String pool,\n"
          + "      long ready, long start, long end, byte flags) {}\n"
          + "  void recordLogicalEdge(long r, int from, int to, byte kind) {}\n"
          + "}\n";

  // the first CPA hooks, before recordLogicalTask gained its trailing flags byte
  private static final String FLAGLESS_PROFILER =
      "package com.datadoghq.profiler;\n"
          + "public final class JavaProfiler {\n"
          + "  void setCurrentTaskId(int id) {}\n"
          + "  void recordLogicalTask(long r, long s, int t, String type, String pool,\n"
          + "      long ready, long start, long end) {}\n"
          + "  void recordLogicalEdge(long r, int from, int to, byte kind) {}\n"
          + "}\n";

  // LINKED_PROFILER plus the edge hook that takes the tick the edge is stamped with
  private static final String EDGE_TICK_PROFILER =
      LINKED_PROFILER.replace(
          "  void suspendActiveRoot()",
          "  void recordLogicalEdge(long r, int from, int to, byte kind, long ticks) {\n"
              + "    CALLS.add(r + \":\" + from + \"->\" + to + \"#\" + kind + \"@\" + ticks);\n"
              + "  }\n"
              + "  void suspendActiveRoot()");

  // LINKED_PROFILER plus the edge hook that names the thread that completed the edge's input
  private static final String EDGE_COMPLETER_PROFILER =
      LINKED_PROFILER.replace(
          "  void suspendActiveRoot()",
          "  void recordLogicalEdgeByCompleter(long r, int from, int to, byte kind) {\n"
              + "    CALLS.add(r + \":\" + from + \"->\" + to + \"#\" + kind + \"!completer\");\n"
              + "  }\n"
              + "  void suspendActiveRoot()");

  // LINKED_PROFILER plus the constant a ddprof that accepts the budget-exhausted flag declares
  private static final String BUDGET_FLAG_PROFILER =
      LINKED_PROFILER.replace(
          "public final class JavaProfiler {\n",
          "public final class JavaProfiler {\n  static final byte FLAG_BUDGET_EXHAUSTED = 4;\n");

  // LINKED_PROFILER plus the constant a ddprof that accepts the root-fallback flag declares
  private static final String ROOT_FALLBACK_PROFILER =
      LINKED_PROFILER.replace(
          "public final class JavaProfiler {\n",
          "public final class JavaProfiler {\n  static final byte FLAG_ROOT_FALLBACK = 8;\n");

  // ROOT_FALLBACK_PROFILER plus the constant a ddprof that accepts the outstanding-window flag
  // declares
  private static final String WINDOW_PROFILER =
      ROOT_FALLBACK_PROFILER.replace(
          "public final class JavaProfiler {\n",
          "public final class JavaProfiler {\n  static final byte FLAG_OUTSTANDING_WINDOW = 16;\n");

  @TempDir Path tempDir;

  @Test
  void pinnedReleasedArtifactLacksTheHooksAndEveryCallIsANoOp() {
    // a ddprof that ships the hooks (a CPA build) is covered by the stub-profiler tests below
    assumeFalse(
        new LogicalTaskBridge(null, reason -> {}).isSupported(),
        "the loaded ddprof ships the CPA hooks");
    assertNull(
        LogicalTaskBridge.findVirtual(
            JavaProfiler.class, "setCurrentTaskId", void.class, int.class),
        "update this test once the pinned ddprof ships the CPA hooks");
    List<String> reports = new ArrayList<>();
    LogicalTaskBridge first = new LogicalTaskBridge(null, reports::add);
    LogicalTaskBridge second = new LogicalTaskBridge(null, reports::add);

    assertFalse(first.isSupported());
    first.reportIfUnsupported();
    second.reportIfUnsupported();
    // a null profiler would throw if any call reached a hook
    first.setCurrentTaskId(2);
    first.recordLogicalTask(1L, 2L, 3, "type", "pool", 4L, 5L, 6L, (byte) 3);
    first.recordLogicalEdge(1L, 1, 2, (byte) 1);
    first.suspendActiveRoot();
    first.resumeActiveRoot();

    assertFalse(first.isActiveRootWaitSupported());
    assertEquals(singletonList(LogicalTaskBridge.MISSING_HOOKS), reports);
  }

  @Test
  void resolvedHooksReceiveTheirArguments() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object profiler = newProfiler(loader);
      List<String> reports = new ArrayList<>();
      Object bridge = newBridge(loader, profiler, reports::add);

      assertEquals(true, invoke(bridge, "isSupported"));
      invoke(bridge, "reportIfUnsupported");
      setCurrentTaskId(bridge, 7);
      recordLogicalTask(bridge);
      recordLogicalEdge(bridge);
      assertEquals(true, invoke(bridge, "isActiveRootWaitSupported"));
      invoke(bridge, "suspendActiveRoot");
      invoke(bridge, "resumeActiveRoot");

      assertEquals(
          java.util.Arrays.asList(
              "task 7",
              "11/12/3/a.B$$Lambda/cpu-intensive-/4/5/6/3",
              "11:2->3#4",
              "suspend",
              "resume"),
          calls(loader));
      assertTrue(reports.isEmpty());
    }
  }

  @Test
  void unparkRefusalsReachTheCounterHook() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      bridge.getClass().getMethod("addUnparkStatesRefused", long.class).invoke(bridge, 3L);

      assertEquals(singletonList("refused 3"), calls(loader));
    }
  }

  @Test
  void aDdprofWithoutTheCounterHookDropsRefusalsAndKeepsTheOtherHooks() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(WAITLESS_PROFILER))) {
      List<String> reports = new ArrayList<>();
      Object bridge = newBridge(loader, newProfiler(loader), reports::add);

      bridge.getClass().getMethod("addUnparkStatesRefused", long.class).invoke(bridge, 3L);
      setCurrentTaskId(bridge, 4);

      assertEquals(singletonList("task 4"), calls(loader));
      assertTrue(reports.isEmpty());
      assertEquals(true, invoke(bridge, "isSupported"));
    }
  }

  @Test
  void aCounterHookWithoutNativeImplementationDisablesTheBridge() throws Exception {
    String source =
        UNLINKED_NATIVE_PROFILER.replace(
            "  private static native void setCurrentTaskId0(int id);\n",
            "  void addCpaUnparkStatesRefused(long d) { addCpaUnparkStatesRefused0(d); }\n"
                + "  private static native void addCpaUnparkStatesRefused0(long d);\n"
                + "  private static void setCurrentTaskId0(int id) {}\n");
    try (URLClassLoader loader = isolatedLoader(compileProfiler(source))) {
      List<String> reports = new ArrayList<>();
      Object bridge = newBridge(loader, newProfiler(loader), reports::add);

      bridge.getClass().getMethod("addUnparkStatesRefused", long.class).invoke(bridge, 3L);

      assertEquals(false, invoke(bridge, "isSupported"));
      assertEquals(singletonList(LogicalTaskBridge.MISSING_NATIVE), reports);
    }
  }

  @Test
  void waitHooksNeedBothMethodsAndLeaveTheOtherHooksEnabled() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(WAITLESS_PROFILER))) {
      List<String> reports = new ArrayList<>();
      Object bridge = newBridge(loader, newProfiler(loader), reports::add);

      assertEquals(true, invoke(bridge, "isSupported"));
      assertEquals(false, invoke(bridge, "isActiveRootWaitSupported"));
      invoke(bridge, "reportIfUnsupported");
      invoke(bridge, "suspendActiveRoot");
      invoke(bridge, "resumeActiveRoot");
      setCurrentTaskId(bridge, 4);

      assertEquals(singletonList("task 4"), calls(loader), "no unmatched suspend reaches it");
      assertTrue(reports.isEmpty());
    }
  }

  @Test
  void cpaWaitAdmissionReachesTheProfilerThatHasIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(CPA_WAIT_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});
      IntPredicate admitFive = task -> task == 5;
      assertEquals(true, setCpaWaitAdmission(bridge, admitFive));
      assertEquals(true, setCpaWaitAdmission(bridge, null));
      assertEquals(java.util.Arrays.asList("admits 5: true", "no admission"), calls(loader));
    }
    try (URLClassLoader loader = isolatedLoader(compileProfiler(WAITLESS_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});
      assertEquals(false, setCpaWaitAdmission(bridge, task -> true), "an older ddprof has none");
      assertTrue(calls(loader).isEmpty());
    }
  }

  private static Object setCpaWaitAdmission(Object bridge, IntPredicate admission)
      throws Exception {
    return bridge
        .getClass()
        .getMethod("setCpaWaitAdmission", IntPredicate.class)
        .invoke(bridge, admission);
  }

  @Test
  void runtimeFailuresAndVmErrorsOfAHookAreSwallowed() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      setCurrentTaskId(bridge, -1);
      setCurrentTaskId(bridge, 99);
      setCurrentTaskId(bridge, 5);

      assertEquals(true, invoke(bridge, "isSupported"), "a failure that is not a link error");
      assertEquals(singletonList("task 5"), calls(loader));
    }
  }

  @Test
  void hookWithoutNativeImplementationDisablesEveryHookAndReportsOnce() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(UNLINKED_NATIVE_PROFILER))) {
      List<String> reports = new ArrayList<>();
      Object bridge = newBridge(loader, newProfiler(loader), reports::add);
      assertEquals(true, invoke(bridge, "isSupported"));

      setCurrentTaskId(bridge, 2);
      setCurrentTaskId(bridge, 3);
      recordLogicalTask(bridge);
      recordLogicalEdge(bridge);

      assertEquals(false, invoke(bridge, "isSupported"));
      assertEquals(singletonList(LogicalTaskBridge.MISSING_NATIVE), reports);
      assertTrue(calls(loader).isEmpty(), "a disabled bridge no longer calls the profiler");
    }
  }

  @Test
  void hookWithAnotherSignatureDoesNotResolve() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(MISMATCHED_PROFILER))) {
      List<String> reports = new ArrayList<>();
      Object bridge = newBridge(loader, newProfiler(loader), reports::add);

      assertEquals(false, invoke(bridge, "isSupported"));
      invoke(bridge, "reportIfUnsupported");
      assertEquals(singletonList(LogicalTaskBridge.MISSING_HOOKS), reports);
    }
  }

  @Test
  void recordLogicalTaskWithoutFlagsDoesNotResolve() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(FLAGLESS_PROFILER))) {
      List<String> reports = new ArrayList<>();
      Object bridge = newBridge(loader, newProfiler(loader), reports::add);

      assertEquals(false, invoke(bridge, "isSupported"));
      invoke(bridge, "reportIfUnsupported");
      assertEquals(singletonList(LogicalTaskBridge.MISSING_HOOKS), reports);
    }
  }

  @Test
  void failingReporterDoesNotReachTheCaller() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(UNLINKED_NATIVE_PROFILER))) {
      Consumer<String> reporter =
          reason -> {
            throw new IllegalStateException("reporter failed");
          };
      Object bridge = newBridge(loader, newProfiler(loader), reporter);

      setCurrentTaskId(bridge, 2);

      assertEquals(false, invoke(bridge, "isSupported"));
    }
  }

  @Test
  void rootAnchorOmitsTheBudgetFlagForADdprofThatLacksIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordRootAnchor(bridge, true);
      recordRootAnchor(bridge, false);

      assertEquals(false, invokeStatic(bridge, "isBudgetFlagSupported"));
      assertEquals(
          java.util.Arrays.asList("11/12/1/root.op//5/5/6/3", "11/12/1/root.op//5/5/6/3"),
          calls(loader),
          "the anchor still arrives, without the flag the ddprof would reject");
    }
  }

  @Test
  void rootAnchorCarriesTheBudgetFlagForADdprofThatDeclaresIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(BUDGET_FLAG_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordRootAnchor(bridge, true);
      recordRootAnchor(bridge, false);

      assertEquals(true, invokeStatic(bridge, "isBudgetFlagSupported"));
      assertEquals(
          java.util.Arrays.asList("11/12/1/root.op//5/5/6/7", "11/12/1/root.op//5/5/6/3"),
          calls(loader));
    }
  }

  @Test
  void rootAnchorOfATruncatedTraceCarriesTheTruncationTickAsItsReadyTime() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(BUDGET_FLAG_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordRootAnchor(bridge, true, 7L);
      recordRootAnchor(bridge, true, 0L);
      recordRootAnchor(bridge, true, 2L);
      recordRootAnchor(bridge, true, 20L);
      recordRootAnchor(bridge, false, 7L);

      assertEquals(
          java.util.Arrays.asList(
              "11/12/1/root.op//7/5/9/7",
              "11/12/1/root.op//5/5/9/7",
              "11/12/1/root.op//5/5/9/7",
              "11/12/1/root.op//9/5/9/7",
              "11/12/1/root.op//5/5/9/3"),
          calls(loader),
          "in range; unknown, so the start; before the start; past the end; not truncated");
    }
  }

  @Test
  void rootAnchorKeepsItsStartAsReadyTimeForADdprofThatLacksTheBudgetFlag() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordRootAnchor(bridge, true, 7L);

      assertEquals(java.util.Collections.singletonList("11/12/1/root.op//5/5/9/3"), calls(loader));
    }
  }

  @Test
  void segmentKeepsTheRootFallbackFlagForADdprofThatDeclaresIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(ROOT_FALLBACK_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalTask(bridge, (byte) (2 | 8));

      assertEquals(
          java.util.Collections.singletonList("11/12/3/a.B$$Lambda/cpu-intensive-/4/5/6/10"),
          calls(loader));
    }
  }

  @Test
  void segmentLosesTheRootFallbackFlagForADdprofThatLacksIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalTask(bridge, (byte) (2 | 8));

      assertEquals(
          java.util.Collections.singletonList("11/12/3/a.B$$Lambda/cpu-intensive-/4/5/6/2"),
          calls(loader),
          "an older ddprof throws on the bit, which would disable the bridge");
      assertEquals(true, invoke(bridge, "isSupported"));
    }
  }

  @Test
  void outstandingWindowOfASummaryIsDroppedForADdprofThatLacksTheFlag() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(ROOT_FALLBACK_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalTask(bridge, (byte) 16, "summary:3:remote:grpc:UNARY:p.S/M");

      assertEquals(
          java.util.Collections.emptyList(),
          calls(loader),
          "without the bit the window would read as busy time");
      assertEquals(true, invoke(bridge, "isSupported"));
    }
  }

  @Test
  void outstandingWindowOfASummaryKeepsItsFlagForADdprofThatDeclaresIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(WINDOW_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalTask(bridge, (byte) 16, "summary:3:remote:grpc:UNARY:p.S/M");

      assertEquals(
          java.util.Collections.singletonList(
              "11/12/3/summary:3:remote:grpc:UNARY:p.S/M/cpu-intensive-/4/5/6/16"),
          calls(loader));
    }
  }

  @Test
  void edgeKeepsItsTickForADdprofThatTakesIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(EDGE_TICK_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalEdgeAt(bridge, 777L);
      recordLogicalEdgeAt(bridge, 1L);

      assertEquals(true, invoke(bridge, "isEdgeTickSupported"));
      assertEquals(java.util.Arrays.asList("11:2->3#1@777", "11:2->3#1@1"), calls(loader));
    }
  }

  @Test
  void edgeWithoutAPositiveTickIsStampedNowEvenForADdprofThatTakesTicks() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(EDGE_TICK_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalEdgeAt(bridge, 0L);
      recordLogicalEdgeAt(bridge, -5L);

      assertEquals(
          java.util.Arrays.asList("11:2->3#1", "11:2->3#1"),
          calls(loader),
          "a tick of 0 would be written as the instant of tick 0, which a ddprof rejects");
    }
  }

  @Test
  void edgeOfADdprofWithoutTickSupportIsStampedNowAndTheBridgeSaysSo() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalEdgeAt(bridge, 777L);

      assertEquals(true, invoke(bridge, "isSupported"));
      assertEquals(false, invoke(bridge, "isEdgeTickSupported"));
      assertEquals(
          java.util.Collections.singletonList("11:2->3#1"),
          calls(loader),
          "the edge still arrives, stamped at the write");
    }
  }

  @Test
  void edgeTickIsNotSupportedWhenTheCpaHooksDoNotResolve() throws Exception {
    // the edge-with-tick hook exists, but the base hooks do not resolve: no CPA event is sent at
    // all
    String source =
        MISMATCHED_PROFILER.replace(
            "  void recordLogicalEdge(long r, int from, int to, byte kind) {}\n",
            "  void recordLogicalEdge(long r, int from, int to, byte kind, long ticks) {}\n");
    try (URLClassLoader loader = isolatedLoader(compileProfiler(source))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      assertEquals(false, invoke(bridge, "isSupported"));
      assertEquals(false, invoke(bridge, "isEdgeTickSupported"));
    }
  }

  @Test
  void edgeOfACompleterIsRecordedByCompleterForADdprofThatNamesIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(EDGE_COMPLETER_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalEdgeByCompleter(bridge);

      assertEquals(true, invoke(bridge, "isEdgeCompleterSupported"));
      assertEquals(java.util.Collections.singletonList("11:2->3#1!completer"), calls(loader));
    }
  }

  @Test
  void edgeOfACompleterIsAPlainEdgeForADdprofThatCannotNameIt() throws Exception {
    try (URLClassLoader loader = isolatedLoader(compileProfiler(LINKED_PROFILER))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      recordLogicalEdgeByCompleter(bridge);

      assertEquals(true, invoke(bridge, "isSupported"));
      assertEquals(false, invoke(bridge, "isEdgeCompleterSupported"));
      assertEquals(
          java.util.Collections.singletonList("11:2->3#1"),
          calls(loader),
          "the edge still arrives, without a completer");
    }
  }

  @Test
  void edgeCompleterIsNotSupportedWhenTheCpaHooksDoNotResolve() throws Exception {
    String source =
        MISMATCHED_PROFILER.replace(
            "  void recordLogicalEdge(long r, int from, int to, byte kind) {}\n",
            "  void recordLogicalEdgeByCompleter(long r, int from, int to, byte kind) {}\n");
    try (URLClassLoader loader = isolatedLoader(compileProfiler(source))) {
      Object bridge = newBridge(loader, newProfiler(loader), reason -> {});

      assertEquals(false, invoke(bridge, "isSupported"));
      assertEquals(false, invoke(bridge, "isEdgeCompleterSupported"));
    }
  }

  private static void recordRootAnchor(Object bridge, boolean budgetExhausted, long truncatedAt)
      throws Exception {
    bridge
        .getClass()
        .getMethod(
            "recordRootAnchor",
            long.class,
            long.class,
            String.class,
            long.class,
            long.class,
            boolean.class,
            long.class)
        .invoke(bridge, 11L, 12L, "root.op", 5L, 9L, budgetExhausted, truncatedAt);
  }

  private static void recordRootAnchor(Object bridge, boolean budgetExhausted) throws Exception {
    bridge
        .getClass()
        .getMethod(
            "recordRootAnchor",
            long.class,
            long.class,
            String.class,
            long.class,
            long.class,
            boolean.class)
        .invoke(bridge, 11L, 12L, "root.op", 5L, 6L, budgetExhausted);
  }

  private static Object invokeStatic(Object bridge, String method) throws Exception {
    return bridge.getClass().getMethod(method).invoke(null);
  }

  private Path compileProfiler(String profilerSource) throws Exception {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assumeTrue(compiler != null, "Compiling the JavaProfiler stub requires a JDK");
    Path source = tempDir.resolve("src/com/datadoghq/profiler/JavaProfiler.java");
    Files.createDirectories(source.getParent());
    Files.write(source, profilerSource.getBytes(UTF_8));
    Path classes = Files.createDirectories(tempDir.resolve("classes"));
    assertEquals(0, compiler.run(null, null, null, "-d", classes.toString(), source.toString()));
    return classes;
  }

  /** Defines the bridge in the same loader and package as the given {@code JavaProfiler}. */
  private static URLClassLoader isolatedLoader(Path profilerClasses) throws Exception {
    URL bridgeClasses = LogicalTaskBridge.class.getProtectionDomain().getCodeSource().getLocation();
    assertNotNull(bridgeClasses);
    return new URLClassLoader(new URL[] {profilerClasses.toUri().toURL(), bridgeClasses}, null);
  }

  private static Object newProfiler(ClassLoader loader) throws Exception {
    return loader.loadClass(JAVA_PROFILER).getDeclaredConstructor().newInstance();
  }

  private static Object newBridge(ClassLoader loader, Object profiler, Consumer<String> reporter)
      throws Exception {
    return loader
        .loadClass(LogicalTaskBridge.class.getName())
        .getConstructor(loader.loadClass(JAVA_PROFILER), Consumer.class)
        .newInstance(profiler, reporter);
  }

  @SuppressWarnings("unchecked")
  private static List<String> calls(ClassLoader loader) throws Exception {
    return (List<String>) loader.loadClass(JAVA_PROFILER).getField("CALLS").get(null);
  }

  private static void setCurrentTaskId(Object bridge, int taskId) throws Exception {
    bridge.getClass().getMethod("setCurrentTaskId", int.class).invoke(bridge, taskId);
  }

  private static void recordLogicalTask(Object bridge) throws Exception {
    recordLogicalTask(bridge, (byte) 3);
  }

  private static void recordLogicalTask(Object bridge, byte flags) throws Exception {
    recordLogicalTask(bridge, flags, "a.B$$Lambda");
  }

  private static void recordLogicalTask(Object bridge, byte flags, String taskType)
      throws Exception {
    bridge
        .getClass()
        .getMethod(
            "recordLogicalTask",
            long.class,
            long.class,
            int.class,
            String.class,
            String.class,
            long.class,
            long.class,
            long.class,
            byte.class)
        .invoke(bridge, 11L, 12L, 3, taskType, "cpu-intensive-", 4L, 5L, 6L, flags);
  }

  private static void recordLogicalEdge(Object bridge) throws Exception {
    bridge
        .getClass()
        .getMethod("recordLogicalEdge", long.class, int.class, int.class, byte.class)
        .invoke(bridge, 11L, 2, 3, (byte) 4);
  }

  private static void recordLogicalEdgeByCompleter(Object bridge) throws Exception {
    bridge
        .getClass()
        .getMethod("recordLogicalEdgeByCompleter", long.class, int.class, int.class, byte.class)
        .invoke(bridge, 11L, 2, 3, (byte) 1);
  }

  private static void recordLogicalEdgeAt(Object bridge, long ticks) throws Exception {
    bridge
        .getClass()
        .getMethod("recordLogicalEdge", long.class, int.class, int.class, byte.class, long.class)
        .invoke(bridge, 11L, 2, 3, (byte) 1, ticks);
  }

  private static Object invoke(Object bridge, String method) throws Exception {
    Method target = bridge.getClass().getMethod(method);
    return target.invoke(bridge);
  }
}
