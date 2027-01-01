// Copyright 2026 Datadog, Inc.
package datadog.smoketest;

import static datadog.smoketest.SmokeTestUtils.checkProcessSuccessfullyEnd;
import static datadog.smoketest.TaskBlockProfilingTestSupport.LOCAL_ROOT_SPAN_ID;
import static datadog.smoketest.TaskBlockProfilingTestSupport.SPAN_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.openjdk.jmc.common.item.Attribute.attr;
import static org.openjdk.jmc.common.unit.UnitLookup.FLAG;
import static org.openjdk.jmc.common.unit.UnitLookup.NANOSECOND;
import static org.openjdk.jmc.common.unit.UnitLookup.TIMESPAN;

import com.datadog.smoketest.profiling.ThreadSleepTaskBlockForkedApp;
import datadog.trace.test.util.Flaky;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.openjdk.jmc.common.IDescribable;
import org.openjdk.jmc.common.item.IAccessorKey;
import org.openjdk.jmc.common.item.IAttribute;
import org.openjdk.jmc.common.item.IItem;
import org.openjdk.jmc.common.item.IItemCollection;
import org.openjdk.jmc.common.item.IItemIterable;
import org.openjdk.jmc.common.item.IMemberAccessor;
import org.openjdk.jmc.common.item.IType;
import org.openjdk.jmc.common.item.ItemFilters;
import org.openjdk.jmc.common.unit.IQuantity;
import org.openjdk.jmc.flightrecorder.jdk.JdkAttributes;

/** End-to-end coverage for synchronous TaskBlock emission around {@code Thread.sleep}. */
@DisabledOnJ9
@Flaky(
    "TaskBlock/wall-clock sampler intermittently produces zero events across JDK versions; root cause is tracked separately")
final class ThreadSleepTaskBlockProfilingTest {
  private static final IAttribute<IQuantity> DURATION =
      attr("duration", "duration", "duration", TIMESPAN);
  private static final IAttribute<Boolean> CONTINUED =
      attr("continued", "continued", "continued", FLAG);
  private Path logFilePath;
  private Path dumpDir;

  @BeforeEach
  void setUp(TestInfo testInfo) throws IOException {
    logFilePath =
        TaskBlockProfilingTestSupport.buildLogFilePath(
            ThreadSleepTaskBlockProfilingTest.class, testInfo, "threadSleep");
    dumpDir = TaskBlockProfilingTestSupport.createDumpDir("dd-profiler-threadsleep-");
  }

  @AfterEach
  void cleanUp() throws IOException {
    TaskBlockProfilingTestSupport.deleteRecursively(dumpDir);
  }

  @Test
  void onlySpanlessPlatformSleepsEmitTaskBlocks() throws Exception {
    Stats stats = runApp();

    assertTrue(
        stats.spanlessPlatformCount > 0,
        "Expected spanless platform sleep TaskBlocks; observed threads=" + stats.observedThreads);
    // Positive control: proves the state classifier below recognizes sleep TaskBlocks.
    assertTrue(
        stats.spanlessSleepingCount > 0,
        "Expected SLEEPING TaskBlocks on the spanless thread; observed=" + stats.spanlessStates);
    assertEquals(
        0,
        stats.activePlatformCount,
        "Active-context sleeps must not emit TaskBlocks; active-thread events="
            + stats.activeEvents);
    assertEquals(0, stats.virtualCount, "Virtual-thread sleeps must not emit TaskBlocks");
    assertFalse(stats.spanlessHasContext, "Spanless sleep TaskBlocks must keep zero span context");
    assertFalse(stats.spanlessMissingThread, "Sleep TaskBlocks must resolve Event Thread");
    assertEquals(
        Collections.emptyList(),
        stats.instrumentationTopFrames,
        "Sleep TaskBlock stacks must not start in the profiler or its instrumentation");
    assertTrue(
        stats.callSiteTopFrames > 0,
        "Sleep exit TaskBlocks must start at the sleeping call site; top frames="
            + stats.topFrames);
    assertCrossRotationDuration(stats);
  }

  /**
   * Needs ddprof to emit continued segments of an open interval at each dump, which only builds
   * that add the {@code continued} field of {@code datadog.TaskBlock} do; older builds record the
   * sleep once, at its exit.
   */
  @Test
  void sleepCrossingUploadsIsSegmented() throws Exception {
    Stats stats = runApp();

    assumeTrue(
        stats.continuedFieldPresent,
        "ddprof does not report continued TaskBlock segments (no 'continued' field)");
    assertTrue(stats.crossRotationCount >= 2, "A sleep crossing uploads must be segmented");
    assertCrossRotationDuration(stats);
  }

  private Stats runApp() throws Exception {
    Process targetProcess =
        TaskBlockProfilingTestSupport.createTaskBlockProcessBuilder(
                "smoke-test-threadsleep-taskblock",
                ThreadSleepTaskBlockForkedApp.class.getName(),
                dumpDir,
                logFilePath)
            .start();

    checkProcessSuccessfullyEnd(targetProcess, logFilePath);

    Stats stats = new Stats();
    for (IItemCollection events : TaskBlockProfilingTestSupport.loadDumpedEvents(dumpDir)) {
      stats.add(events);
    }
    assertFalse(
        TaskBlockProfilingTestSupport.logContainsAny(
            logFilePath,
            "Failed to handle exception in instrumentation for "
                + ThreadSleepTaskBlockForkedApp.class.getName(),
            "Unexpected checked exception from ddprof TaskBlock hook"),
        "Thread.sleep TaskBlock instrumentation failed");
    return stats;
  }

  private static void assertCrossRotationDuration(Stats stats) {
    assertTrue(stats.crossRotationCount >= 1, "Expected the sleep that crosses uploads");
    double expectedCrossRotationNanos =
        ThreadSleepTaskBlockForkedApp.CROSS_ROTATION_SLEEP_MILLIS * 1_000_000.0;
    assertTrue(
        stats.crossRotationDurationNanos >= expectedCrossRotationNanos * 0.75,
        "Rotation lost sleep duration: " + stats.crossRotationDurationNanos);
    assertTrue(
        stats.crossRotationDurationNanos <= expectedCrossRotationNanos * 1.25,
        "Rotation duplicated sleep duration: " + stats.crossRotationDurationNanos);
  }

  private static final class Stats {
    private long spanlessPlatformCount;
    private long activePlatformCount;
    private final List<String> activeEvents = new ArrayList<>();
    private long spanlessSleepingCount;
    private final Set<String> spanlessStates = new HashSet<>();
    private long virtualCount;
    private boolean spanlessHasContext;
    private boolean spanlessMissingThread;
    private long callSiteTopFrames;
    private final List<String> instrumentationTopFrames = new ArrayList<>();
    private final Set<String> topFrames = new HashSet<>();
    private boolean continuedFieldPresent;
    private long crossRotationCount;
    private double crossRotationDurationNanos;
    private final Set<String> observedThreads = new HashSet<>();

    /** Looks a field up by name, so the test does not depend on how JMC types the field. */
    private static IMemberAccessor<?, IItem> accessor(IType<IItem> type, String field) {
      for (Map.Entry<IAccessorKey<?>, ? extends IDescribable> entry :
          type.getAccessorKeys().entrySet()) {
        if (field.equals(entry.getKey().getIdentifier())) {
          return type.getAccessor(entry.getKey());
        }
      }
      return null;
    }

    @SuppressWarnings("unchecked")
    private void add(IItemCollection events) {
      for (IItemIterable items : events.apply(ItemFilters.type("datadog.TaskBlock"))) {
        TaskBlockProfilingTestSupport.assertFinalTaskBlockSchema(items);
        continuedFieldPresent |= CONTINUED.getAccessor(items.getType()) != null;
        IMemberAccessor<String, IItem> threadAccessor =
            JdkAttributes.EVENT_THREAD_NAME.getAccessor(items.getType());
        IMemberAccessor<IQuantity, IItem> spanAccessor = SPAN_ID.getAccessor(items.getType());
        IMemberAccessor<IQuantity, IItem> rootAccessor =
            LOCAL_ROOT_SPAN_ID.getAccessor(items.getType());
        IMemberAccessor<IQuantity, IItem> durationAccessor = DURATION.getAccessor(items.getType());
        IMemberAccessor<?, IItem> stateAccessor =
            accessor(items.getType(), "observedBlockingState");
        IMemberAccessor<Boolean, IItem> continuedAccessor =
            (IMemberAccessor<Boolean, IItem>) accessor(items.getType(), "continued");
        for (IItem item : items) {
          String state =
              stateAccessor == null ? "?" : String.valueOf(stateAccessor.getMember(item));
          String thread = threadAccessor == null ? null : threadAccessor.getMember(item);
          observedThreads.add(thread);
          spanlessMissingThread |= thread == null || thread.isEmpty();
          if (ThreadSleepTaskBlockForkedApp.SPANLESS_PLATFORM_THREAD.equals(thread)) {
            spanlessPlatformCount++;
            String top = TaskBlockProfilingTestSupport.topFrame(items, item);
            topFrames.add(top);
            if (TaskBlockProfilingTestSupport.isInstrumentationFrame(top)) {
              instrumentationTopFrames.add(top);
            } else if (ThreadSleepTaskBlockForkedApp.class.getName().concat(".sleep").equals(top)) {
              callSiteTopFrames++;
            }
            spanlessStates.add(state);
            if (state.contains("SLEEPING")) {
              spanlessSleepingCount++;
            }
            spanlessHasContext |=
                spanAccessor.getMember(item).longValue() != 0L
                    || rootAccessor.getMember(item).longValue() != 0L;
          } else if (ThreadSleepTaskBlockForkedApp.ACTIVE_PLATFORM_THREAD.equals(thread)) {
            // The thread runs briefly without a span before and after its traced sleeps; span-free
            // TaskBlocks there (e.g. class-loading contention) are not sleeps and are listed only.
            boolean sleeping = state.contains("SLEEPING");
            if (sleeping) {
              activePlatformCount++;
            }
            activeEvents.add(
                (sleeping ? "SLEEP " : "other ")
                    + "state="
                    + state
                    + ", continued="
                    + (continuedAccessor == null ? null : continuedAccessor.getMember(item))
                    + ", spanId="
                    + spanAccessor.getMember(item).longValue()
                    + ", localRootSpanId="
                    + rootAccessor.getMember(item).longValue()
                    + ", durationNanos="
                    + durationAccessor.getMember(item).doubleValueIn(NANOSECOND));
          } else if (ThreadSleepTaskBlockForkedApp.VIRTUAL_THREAD.equals(thread)) {
            virtualCount++;
          } else if (ThreadSleepTaskBlockForkedApp.CROSS_ROTATION_THREAD.equals(thread)) {
            crossRotationCount++;
            crossRotationDurationNanos +=
                durationAccessor.getMember(item).doubleValueIn(NANOSECOND);
          }
        }
      }
    }
  }
}
