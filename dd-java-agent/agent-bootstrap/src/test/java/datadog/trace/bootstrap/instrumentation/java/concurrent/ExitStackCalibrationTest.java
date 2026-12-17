// Copyright 2026 Datadog, Inc.
package datadog.trace.bootstrap.instrumentation.java.concurrent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.environment.JavaVirtualMachine;
import datadog.trace.bootstrap.WeakMap;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ddprof starts the stacks of exit TaskBlocks at the distance it measures for the calibration
 * probe. These tests pin the probe to the exits it stands for: if an advice or helper change adds
 * or drops a frame on one side only, a distance below differs.
 */
class ExitStackCalibrationTest {
  private static final String MARKER = "ddprofExitStackMarker";
  private static final long PARK_PROBE_BLOCKER = 0x7DD0F0DE00000001L;
  private static final long PAIRED_PROBE_TOKEN = 1L;

  private AgentTracer.TracerAPI previousTracer;
  private StackRecorder recorder;

  @BeforeAll
  static void registerWeakMapSupplier() {
    WeakMap.Supplier.registerIfAbsent(
        new WeakMap.Supplier() {
          @Override
          protected <K, V> WeakMap<K, V> get() {
            return new MapBackedWeakMap<>();
          }
        });
  }

  @BeforeEach
  void setUp() {
    ExitStackCalibration.resetForTest();
    recorder = new StackRecorder();
    previousTracer = AgentTracer.get();
    AgentTracer.TracerAPI tracer = mock(AgentTracer.TracerAPI.class);
    when(tracer.getProfilingContext()).thenReturn(recorder.integration);
    AgentTracer.forceRegister(tracer);
  }

  @AfterEach
  void tearDown() {
    AgentTracer.forceRegister(previousTracer);
  }

  @Test
  void parkProbeCallsParkExitWithTheCalibrationBlocker() {
    ExitStackCalibration.calibrate(recorder.integration);

    assertEquals(PARK_PROBE_BLOCKER, recorder.parkBlocker);
    assertEquals(0L, recorder.parkUnblockingSpanId);
  }

  @Test
  void pairedProbeCallsEndTaskBlockWithTheCalibrationToken() {
    ExitStackCalibration.calibrate(recorder.integration);

    assertEquals(PAIRED_PROBE_TOKEN, recorder.endToken);
  }

  @Test
  void parkProbeIsAsFarFromTheProfilerAsTheAdvice() {
    ExitStackCalibration.calibrate(recorder.integration);
    int probe = recorder.parkDistance(MARKER);

    parkSite();

    assertTrue(probe > 1, "The probe must cross the helper frames");
    assertEquals(probe, recorder.parkDistance("parkSite"));
  }

  @Test
  void pairedProbesMatchEverySleepVariantInDistanceAndEntryMethod() throws Exception {
    ExitStackCalibration.calibrate(recorder.integration);
    List<StackTraceElement[]> probes = new ArrayList<>(recorder.endStacks);
    assertEquals(4, probes.size(), "one probe per sleep variant");

    recorder.endStacks.clear();
    sleepMillisSite();
    sleepNanosSite();
    sleepUnitSite();
    sleepDurationSite();
    String[] sites = {"sleepMillisSite", "sleepNanosSite", "sleepUnitSite", "sleepDurationSite"};
    assertEquals(4, recorder.endStacks.size());
    for (int i = 0; i < 4; i++) {
      int probe = recorder.distance(probes.get(i), MARKER);
      assertTrue(probe > 1, "The probe must cross the helper frames");
      assertEquals(probe, recorder.distance(recorder.endStacks.get(i), sites[i]));
      assertEquals(
          entryMethod(probes.get(i), MARKER),
          entryMethod(recorder.endStacks.get(i), sites[i]),
          "ddprof anchors the stack on this frame");
    }
  }

  @Test
  void parkProbeEntersThroughTheMethodTheAdviceCalls() {
    ExitStackCalibration.calibrate(recorder.integration);
    StackTraceElement[] probe = recorder.parkStack;

    parkSite();

    assertEquals(entryMethod(probe, MARKER), entryMethod(recorder.parkStack, "parkSite"));
  }

  @Test
  void parkProbeDoesNotDrainPendingUnparkAttribution() {
    Thread current = Thread.currentThread();
    LockSupportHelper.UnparkState state = new LockSupportHelper.UnparkState();
    state.unblockingSpanId = 31L;
    LockSupportHelper.UNPARKING_STATE.put(current, state);
    try {
      ExitStackCalibration.calibrate(recorder.integration);

      assertEquals(PARK_PROBE_BLOCKER, recorder.parkBlocker);
      assertEquals(0L, recorder.parkUnblockingSpanId);
      assertEquals(31L, state.unblockingSpanId);
    } finally {
      LockSupportHelper.UNPARKING_STATE.remove(current);
    }
  }

  @Test
  void userSleepWithTheSentinelKeepsItsSemanticsAndDoesNotCalibrate() {
    assertThrows(IllegalArgumentException.class, () -> TaskBlockHelper.sleep(Long.MIN_VALUE));
    assertThrows(IllegalArgumentException.class, () -> TaskBlockHelper.sleep(Long.MIN_VALUE, 0));
    // TimeUnit.sleep returns silently for a non-positive timeout.
    assertDoesNotThrow(() -> TaskBlockHelper.sleep(TimeUnit.NANOSECONDS, Long.MIN_VALUE));

    assertEquals(0, recorder.endStacks.size());
  }

  @Test
  void probesStopCallingTheProfilerOnceTheCalibrationEnds() {
    ExitStackCalibration.calibrate(recorder.integration);
    int probes = recorder.endStacks.size();

    assertThrows(IllegalArgumentException.class, () -> TaskBlockHelper.sleep(Long.MIN_VALUE));

    assertEquals(probes, recorder.endStacks.size());
  }

  @Test
  void eachExitKindIsCalibratedOncePerJvm() {
    ExitStackCalibration.calibrate(recorder.integration);
    int parks = recorder.parkCalls;
    int ends = recorder.endStacks.size();
    assertEquals(1, parks);

    ExitStackCalibration.calibrate(recorder.integration);
    ExitStackCalibration.calibratePark(recorder.integration);

    assertEquals(parks, recorder.parkCalls);
    assertEquals(ends, recorder.endStacks.size());
  }

  @Test
  void sleepProbesWaitForTheTracerToExposeTheIntegration() {
    ProfilingContextIntegration other = mock(ProfilingContextIntegration.class);

    ExitStackCalibration.calibrate(other);

    assertEquals(0, recorder.endStacks.size());
    ExitStackCalibration.calibrate(recorder.integration);
    assertEquals(4, recorder.endStacks.size());
  }

  @Test
  void pairedProbeIsNotCountedAsDroppedCompletion() {
    recorder.endResult = false;
    long before = TaskBlockHelper.droppedCompletions();

    ExitStackCalibration.calibrate(recorder.integration);

    assertEquals(PAIRED_PROBE_TOKEN, recorder.endToken);
    assertEquals(before, TaskBlockHelper.droppedCompletions());
  }

  @Test
  void missingIntegrationAndFailingProbesAreContained() {
    assertDoesNotThrow(() -> ExitStackCalibration.calibrate(null));
    recorder.failing = true;
    assertDoesNotThrow(() -> ExitStackCalibration.calibrate(recorder.integration));
  }

  /** Calls the helper the way the LockSupport advice does after a platform park. */
  private void parkSite() {
    LockSupportHelper.parkExit(recorder.integration, 42L, 0L, null);
  }

  private void sleepMillisSite() throws InterruptedException {
    TaskBlockHelper.sleep(1L);
  }

  private void sleepNanosSite() throws InterruptedException {
    TaskBlockHelper.sleep(1L, 0);
  }

  private void sleepUnitSite() throws InterruptedException {
    TaskBlockHelper.sleep(TimeUnit.MILLISECONDS, 1L);
  }

  private void sleepDurationSite() throws InterruptedException {
    try {
      TaskBlockHelper.sleepDuration(Duration.ofMillis(1));
    } catch (NoSuchMethodError e) {
      // Thread.sleep(Duration) exists from JDK 19; the exit is recorded before the error.
      if (JavaVirtualMachine.isJavaVersionAtLeast(19)) {
        throw e;
      }
    }
  }

  /** The method the frame at {@code site} called: what ddprof reads as the anchor. */
  private static String entryMethod(StackTraceElement[] stack, String site) {
    for (int i = 1; i < stack.length; i++) {
      if (stack[i].getMethodName().equals(site)) {
        // The line tells overloads of the same name apart.
        return stack[i - 1].getClassName()
            + "."
            + stack[i - 1].getMethodName()
            + ":"
            + stack[i - 1].getLineNumber();
      }
    }
    throw new AssertionError("no frame " + site);
  }

  /** Captures the stack of the exit calls the way ddprof's native side sees them. */
  private static final class StackRecorder {
    final ProfilingContextIntegration integration = mock(ProfilingContextIntegration.class);
    long parkBlocker;
    long parkUnblockingSpanId;
    long endToken;
    boolean endResult = true;
    boolean failing;
    int parkCalls;
    StackTraceElement[] parkStack;
    final List<StackTraceElement[]> endStacks = new ArrayList<>();

    StackRecorder() {
      doAnswer(
              invocation -> {
                if (failing) {
                  throw new IllegalStateException("park");
                }
                parkBlocker = invocation.getArgument(0);
                parkUnblockingSpanId = invocation.getArgument(1);
                parkCalls++;
                parkStack = new Throwable().getStackTrace();
                return null;
              })
          .when(integration)
          .parkExit(anyLong(), anyLong());
      when(integration.beginTaskBlock()).thenReturn(77L);
      when(integration.endTaskBlock(anyLong(), anyLong(), anyLong()))
          .thenAnswer(invocation -> {
            if (failing) {
              throw new IllegalStateException("end");
            }
            endToken = invocation.getArgument(0);
            endStacks.add(new Throwable().getStackTrace());
            return endResult;
          });
    }

    int parkDistance(String method) {
      return distance(parkStack, method);
    }

    /**
     * Frames between the first frame outside Mockito's interceptor (the one calling the mock) and
     * {@code method}.
     */
    int distance(StackTraceElement[] stack, String method) {
      int fromIndex = -1;
      for (int i = 0; i < stack.length; i++) {
        if (stack[i].getClassName().startsWith("datadog.trace.bootstrap.instrumentation.java.")
            && !stack[i].getClassName().equals(StackRecorder.class.getName())
            && !stack[i].getClassName().contains("ExitStackCalibrationTest")) {
          fromIndex = i;
          break;
        }
      }
      int toIndex = indexOf(stack, null, method);
      assertTrue(fromIndex >= 0 && toIndex > fromIndex, "frames before " + method);
      return toIndex - fromIndex;
    }

    private static int indexOf(StackTraceElement[] stack, String className, String method) {
      for (int i = 0; i < stack.length; i++) {
        if (stack[i].getMethodName().equals(method)
            && (className == null || stack[i].getClassName().equals(className))) {
          return i;
        }
      }
      return -1;
    }
  }

  private static final class MapBackedWeakMap<K, V> implements WeakMap<K, V> {
    private final ConcurrentMap<K, V> delegate = new ConcurrentHashMap<>();

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public boolean containsKey(K target) {
      return delegate.containsKey(target);
    }

    @Override
    public V get(K key) {
      return delegate.get(key);
    }

    @Override
    public void put(K key, V value) {
      delegate.put(key, value);
    }

    @Override
    public void putIfAbsent(K key, V value) {
      delegate.putIfAbsent(key, value);
    }

    @Override
    public V computeIfAbsent(K key, Function<? super K, ? extends V> supplier) {
      return delegate.computeIfAbsent(key, supplier);
    }

    @Override
    public V remove(K key) {
      return delegate.remove(key);
    }
  }
}
