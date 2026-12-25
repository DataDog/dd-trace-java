package datadog.trace.instrumentation.junit5;

import datadog.trace.api.civisibility.DDTest;
import datadog.trace.api.civisibility.DDTestSuite;
import datadog.trace.api.civisibility.InstrumentationBridge;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.util.ConcurrentEnumMap;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestEngine;

public abstract class TestEventsHandlerHolder {

  // store one handler per framework running
  public static final Map<
          TestFrameworkInstrumentation, TestEventsHandler<TestDescriptor, TestDescriptor>>
      HANDLERS = new ConcurrentEnumMap<>(TestFrameworkInstrumentation.class);

  private static final int MAX_REPORTED_UNSUPPORTED_ENGINES = 4;
  private static final Map<String, String> ENGINE_VERSIONS = new ConcurrentHashMap<>();
  private static final Set<String> REPORTED_UNSUPPORTED_RETRY_ENGINES = new HashSet<>();
  private static volatile boolean hasFailedSnapshotDescriptors;
  private static final Set<Class<?>> FAILED_SNAPSHOT_DESCRIPTORS =
      Collections.newSetFromMap(new WeakHashMap<>());

  private static volatile ContextStore<TestDescriptor, TestExecutionTracker>
      EXECUTION_TRACKER_STORE;
  private static final ThreadLocal<Throwable> SUPPRESSED_FAILURE = new ThreadLocal<>();
  private static final ThreadLocal<Throwable> CURRENT_ATTEMPT_SUPPRESSED_FAILURE =
      new ThreadLocal<>();

  public static void setSuppressedFailure(Throwable throwable) {
    SUPPRESSED_FAILURE.set(throwable);
  }

  @Nullable
  public static Throwable takeSuppressedFailure() {
    Throwable throwable = SUPPRESSED_FAILURE.get();
    SUPPRESSED_FAILURE.remove();
    return throwable;
  }

  public static void clearSuppressedFailure() {
    SUPPRESSED_FAILURE.remove();
  }

  public static void markCurrentAttemptFailureSuppressed(Throwable throwable) {
    CURRENT_ATTEMPT_SUPPRESSED_FAILURE.set(throwable);
  }

  public static boolean isCurrentAttemptFailureSuppressed(@Nullable Throwable throwable) {
    return throwable != null && CURRENT_ATTEMPT_SUPPRESSED_FAILURE.get() == throwable;
  }

  public static boolean consumeCurrentAttemptFailureSuppressed(@Nullable Throwable throwable) {
    Throwable suppressed = CURRENT_ATTEMPT_SUPPRESSED_FAILURE.get();
    CURRENT_ATTEMPT_SUPPRESSED_FAILURE.remove();
    return throwable != null && suppressed == throwable;
  }

  public static void clearCurrentAttemptFailureSuppressed() {
    CURRENT_ATTEMPT_SUPPRESSED_FAILURE.remove();
  }

  @SuppressFBWarnings(
      value = "USO_UNSAFE_STATIC_METHOD_SYNCHRONIZATION",
      justification = "Holder class not exposed to application code; locking on its Class is safe")
  public static synchronized void setExecutionTrackerStore(
      ContextStore<TestDescriptor, TestExecutionTracker> executionTrackerStore) {
    if (EXECUTION_TRACKER_STORE == null) {
      EXECUTION_TRACKER_STORE = executionTrackerStore;
    }
  }

  public static void setExecutionTracker(
      TestDescriptor testDescriptor, TestExecutionTracker tracker) {
    if (EXECUTION_TRACKER_STORE != null) {
      EXECUTION_TRACKER_STORE.put(testDescriptor, tracker);
    }
  }

  public static TestExecutionTracker getExecutionTracker(TestDescriptor testDescriptor) {
    if (EXECUTION_TRACKER_STORE != null) {
      return EXECUTION_TRACKER_STORE.get(testDescriptor);
    } else {
      return null;
    }
  }

  public static void registerEngineVersion(@Nullable String engineId, @Nullable String version) {
    if (engineId != null && version != null && !version.isEmpty()) {
      ENGINE_VERSIONS.put(engineId, version);
    }
  }

  @Nullable
  public static String getEngineVersion(@Nullable String engineId) {
    return engineId != null ? ENGINE_VERSIONS.get(engineId) : null;
  }

  public static boolean markUnsupportedRetriesReported(String engineKey) {
    synchronized (REPORTED_UNSUPPORTED_RETRY_ENGINES) {
      return REPORTED_UNSUPPORTED_RETRY_ENGINES.size() < MAX_REPORTED_UNSUPPORTED_ENGINES
          && REPORTED_UNSUPPORTED_RETRY_ENGINES.add(engineKey);
    }
  }

  public static boolean isDescriptorSnapshotFailed(Class<?> descriptorClass) {
    if (!hasFailedSnapshotDescriptors) {
      return false;
    }
    synchronized (FAILED_SNAPSHOT_DESCRIPTORS) {
      return FAILED_SNAPSHOT_DESCRIPTORS.contains(descriptorClass);
    }
  }

  public static void markDescriptorSnapshotFailed(Class<?> descriptorClass) {
    synchronized (FAILED_SNAPSHOT_DESCRIPTORS) {
      FAILED_SNAPSHOT_DESCRIPTORS.add(descriptorClass);
      hasFailedSnapshotDescriptors = true;
    }
  }

  @SuppressFBWarnings(
      value = "USO_UNSAFE_STATIC_METHOD_SYNCHRONIZATION",
      justification = "Holder class not exposed to application code; locking on its Class is safe")
  public static synchronized void start(
      TestEngine testEngine,
      ContextStore<TestDescriptor, DDTestSuite> suiteStore,
      ContextStore<TestDescriptor, DDTest> testStore) {
    registerEngineVersion(testEngine.getId(), JUnitPlatformUtils.getFrameworkVersion(testEngine));
    TestFrameworkInstrumentation framework = JUnitPlatformUtils.engineToFramework(testEngine);
    TestEventsHandler<TestDescriptor, TestDescriptor> handler = HANDLERS.get(framework);
    if (handler == null) {
      handler =
          InstrumentationBridge.createTestEventsHandler(
              framework.name().toLowerCase(Locale.ROOT),
              suiteStore,
              testStore,
              JUnitPlatformUtils.capabilities(testEngine));
      HANDLERS.put(framework, handler);
    }
  }

  /** Used by instrumentation tests */
  @SuppressFBWarnings(
      value = "USO_UNSAFE_STATIC_METHOD_SYNCHRONIZATION",
      justification = "Holder class not exposed to application code; locking on its Class is safe")
  public static synchronized void stop() {
    for (TestEventsHandler<TestDescriptor, TestDescriptor> handler : HANDLERS.values()) {
      handler.close();
    }
    HANDLERS.clear();
    ENGINE_VERSIONS.clear();
    synchronized (REPORTED_UNSUPPORTED_RETRY_ENGINES) {
      REPORTED_UNSUPPORTED_RETRY_ENGINES.clear();
    }
    synchronized (FAILED_SNAPSHOT_DESCRIPTORS) {
      FAILED_SNAPSHOT_DESCRIPTORS.clear();
      hasFailedSnapshotDescriptors = false;
    }
  }

  private TestEventsHandlerHolder() {}
}
