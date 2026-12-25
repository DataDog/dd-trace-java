package org.example;

import datadog.trace.instrumentation.junit5.execution.RetryDescriptorFactories;
import datadog.trace.instrumentation.junit5.execution.RetryDescriptorFactory;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.AssumptionViolatedException;
import org.junit.platform.engine.EngineDiscoveryRequest;
import org.junit.platform.engine.ExecutionRequest;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.EngineDescriptor;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.engine.support.hierarchical.EngineExecutionContext;
import org.junit.platform.engine.support.hierarchical.HierarchicalTestEngine;
import org.junit.platform.engine.support.hierarchical.Node;
import org.junit.platform.engine.support.hierarchical.ThrowableCollector;
import org.opentest4j.TestAbortedException;

/**
 * Minimal third-party {@link HierarchicalTestEngine} used to test graceful retry degradation and
 * telemetry for engines without a working {@code RetryDescriptorFactory}.
 */
public class TestRetryEngine extends HierarchicalTestEngine<EngineExecutionContext>
    implements AutoCloseable {
  public static final class CustomEngineAbortException extends RuntimeException {
    public CustomEngineAbortException(String message) {
      super(message);
    }
  }

  public static final class LegacyAssumptionSubclassException extends AssumptionViolatedException {
    public LegacyAssumptionSubclassException(String message) {
      super(message);
    }
  }

  private final String engineId;
  private final String version;
  private final int failCount;
  private final int passCountBeforeFail;
  private final long prepareDelayMillis;
  private final boolean customEngineAbortOnFirst;
  private final boolean customEngineAbortOnSecond;
  private final boolean customEngineFailsOnTestAborted;
  private final boolean legacyAssumptionExactSkip;
  private final boolean legacyAssumptionSubclassFailure;
  private final boolean cleanupFailure;
  private final long testDelayMillis;
  private final boolean registeredFactory;
  private final int leafCount;
  private final boolean includeFailingSnapshotLeaf;
  public final AtomicInteger canCopyCalls = new AtomicInteger();
  public final AtomicInteger copyCalls = new AtomicInteger();
  public int executions;
  public int failingSnapshotExecutions;
  public int supportedLeafExecutions;

  public TestRetryEngine(String engineId, String version, int failCount) {
    this(
        engineId, version, failCount, 0, 0L, 0L, false, false, false, false, false, false, false, 1,
        false);
  }

  private TestRetryEngine(
      String engineId,
      String version,
      int failCount,
      boolean registeredFactory,
      int leafCount,
      boolean includeFailingSnapshotLeaf) {
    this(
        engineId,
        version,
        failCount,
        0,
        0L,
        0L,
        false,
        false,
        false,
        false,
        false,
        false,
        registeredFactory,
        leafCount,
        includeFailingSnapshotLeaf);
  }

  private TestRetryEngine(
      String engineId,
      String version,
      int failCount,
      int passCountBeforeFail,
      long prepareDelayMillis,
      long testDelayMillis,
      boolean customEngineAbortOnFirst,
      boolean customEngineAbortOnSecond,
      boolean customEngineFailsOnTestAborted,
      boolean legacyAssumptionExactSkip,
      boolean legacyAssumptionSubclassFailure,
      boolean cleanupFailure,
      boolean registeredFactory,
      int leafCount,
      boolean includeFailingSnapshotLeaf) {
    this.engineId = engineId;
    this.version = version;
    this.failCount = failCount;
    this.passCountBeforeFail = passCountBeforeFail;
    this.prepareDelayMillis = prepareDelayMillis;
    this.testDelayMillis = testDelayMillis;
    this.customEngineAbortOnFirst = customEngineAbortOnFirst;
    this.customEngineAbortOnSecond = customEngineAbortOnSecond;
    this.customEngineFailsOnTestAborted = customEngineFailsOnTestAborted;
    this.legacyAssumptionExactSkip = legacyAssumptionExactSkip;
    this.legacyAssumptionSubclassFailure = legacyAssumptionSubclassFailure;
    this.cleanupFailure = cleanupFailure;
    this.registeredFactory = registeredFactory;
    this.leafCount = leafCount;
    this.includeFailingSnapshotLeaf = includeFailingSnapshotLeaf;
  }

  /** Registers a factory whose {@code canCopy} returns true but {@code copy} returns null. */
  public static TestRetryEngine withFailingFactory(String version, int failCount) {
    return withFailingFactory(version, failCount, 1);
  }

  /**
   * Registers a factory whose {@code canCopy} returns true but {@code copy} returns null, with
   * {@code leafCount} test leaves.
   */
  public static TestRetryEngine withFailingFactory(String version, int failCount, int leafCount) {
    String engineId = "custom-failing-factory-" + UUID.randomUUID();
    TestRetryEngine engine =
        new TestRetryEngine(engineId, version, failCount, true, leafCount, false);
    RetryDescriptorFactories.register(
        engineId,
        new RetryDescriptorFactory() {
          @Override
          public boolean canCopy(TestDescriptor original) {
            engine.canCopyCalls.incrementAndGet();
            return true;
          }

          @Override
          public TestDescriptor copy(TestDescriptor original, UniqueId newId) {
            engine.copyCalls.incrementAndGet();
            return null;
          }
        });
    return engine;
  }

  /**
   * Registers a factory that succeeds when capturing the initial snapshot (same unique ID) but
   * returns null when asked to construct a suffixed retry descriptor.
   */
  public static TestRetryEngine withFailingRetryFactory(String version, int failCount) {
    return withFailingRetryFactory(version, failCount, 1);
  }

  /**
   * Registers a factory that succeeds when capturing the initial snapshot (same unique ID) but
   * returns null when asked to construct a suffixed retry descriptor, with {@code leafCount}
   * sibling test leaves.
   */
  public static TestRetryEngine withFailingRetryFactory(
      String version, int failCount, int leafCount) {
    String engineId = "custom-failing-retry-" + UUID.randomUUID();
    TestRetryEngine engine =
        new TestRetryEngine(engineId, version, failCount, true, leafCount, false);
    RetryDescriptorFactories.register(
        engineId,
        new RetryDescriptorFactory() {
          @Override
          public boolean canCopy(TestDescriptor original) {
            engine.canCopyCalls.incrementAndGet();
            return original instanceof Leaf;
          }

          @Override
          public TestDescriptor copy(TestDescriptor original, UniqueId newId) {
            engine.copyCalls.incrementAndGet();
            if (newId.equals(original.getUniqueId())) {
              return engine.new Leaf(newId, ((Leaf) original).methodName);
            }
            return null;
          }
        });
    return engine;
  }

  /**
   * Registers a factory that succeeds for the initial snapshot and the first retry (suffix {@code
   * 1}) but returns null for subsequent retries, exercising later-attempt preflight finalization.
   */
  public static TestRetryEngine withFailingLaterRetryFactory(String version, int failCount) {
    return withFailingLaterRetryFactory(version, failCount, 0);
  }

  /**
   * Registers a later-retry-failing engine whose first {@code passCountBeforeFail} executions pass
   * and subsequent executions fail.
   */
  public static TestRetryEngine withFailingLaterRetryFactoryPassThenFail(
      String version, int passCountBeforeFail) {
    return withFailingLaterRetryFactory(version, 0, passCountBeforeFail);
  }

  private static TestRetryEngine withFailingLaterRetryFactory(
      String version, int failCount, int passCountBeforeFail) {
    String engineId = "custom-failing-later-retry-" + UUID.randomUUID();
    TestRetryEngine engine =
        new TestRetryEngine(
            engineId,
            version,
            failCount,
            passCountBeforeFail,
            0L,
            0L,
            false,
            false,
            false,
            false,
            false,
            false,
            true,
            1,
            false);
    RetryDescriptorFactories.register(
        engineId,
        new RetryDescriptorFactory() {
          @Override
          public boolean canCopy(TestDescriptor original) {
            engine.canCopyCalls.incrementAndGet();
            return original instanceof Leaf;
          }

          @Override
          public TestDescriptor copy(TestDescriptor original, UniqueId newId) {
            engine.copyCalls.incrementAndGet();
            if (newId.equals(original.getUniqueId())
                || "1".equals(newId.getLastSegment().getValue())) {
              return engine.new Leaf(newId, ((Leaf) original).methodName);
            }
            return null;
          }
        });
    return engine;
  }

  /**
   * Registers an engine whose {@code Node.prepare()} sleeps for {@code prepareDelayMillis} before
   * {@code executionStarted} while the test body itself fails once quickly and then passes.
   */
  public static TestRetryEngine withSlowPrepareFailThenPass(
      String version, long prepareDelayMillis) {
    String engineId = "custom-slow-prepare-" + UUID.randomUUID();
    return registerLeafRetryFactory(
        new TestRetryEngine(
            engineId,
            version,
            1,
            0,
            prepareDelayMillis,
            0L,
            false,
            false,
            false,
            false,
            false,
            false,
            true,
            1,
            false));
  }

  /**
   * Registers a retry-capable engine whose own {@code ThrowableCollector} classifies {@link
   * CustomEngineAbortException} as an aborted execution.
   */
  public static TestRetryEngine withCustomEngineAbort(String version) {
    String engineId = "custom-engine-abort-" + UUID.randomUUID();
    return registerLeafRetryFactory(
        new TestRetryEngine(
            engineId, version, 0, 0, 0L, 0L, true, false, false, false, false, false, true, 1,
            false));
  }

  /**
   * Registers a retry-capable engine whose first execution fails and whose retry aborts with {@link
   * CustomEngineAbortException}.
   */
  public static TestRetryEngine withFailThenCustomEngineAbort(String version) {
    String engineId = "custom-fail-then-abort-" + UUID.randomUUID();
    return registerLeafRetryFactory(
        new TestRetryEngine(
            engineId, version, 1, 0, 0L, 0L, false, true, false, false, false, false, true, 1,
            false));
  }

  /**
   * Registers a retry-capable engine using JUnit Platform's default {@code
   * OpenTest4JAwareThrowableCollector} whose test throws an exact JUnit 4 {@link
   * AssumptionViolatedException}.
   */
  public static TestRetryEngine withLegacyAssumptionExactSkip(String version) {
    String engineId = "custom-legacy-assumption-exact-" + UUID.randomUUID();
    return registerLeafRetryFactory(
        new TestRetryEngine(
            engineId, version, 0, 0, 0L, 0L, false, false, false, true, false, false, true, 1,
            false));
  }

  /**
   * Registers a retry-capable engine using JUnit Platform's default {@code
   * OpenTest4JAwareThrowableCollector} whose test throws an exact JUnit 4 {@link
   * AssumptionViolatedException} followed by a cleanup failure.
   */
  public static TestRetryEngine withLegacyAssumptionThenCleanupFailure(String version) {
    String engineId = "custom-legacy-assumption-cleanup-" + UUID.randomUUID();
    return registerLeafRetryFactory(
        new TestRetryEngine(
            engineId, version, 0, 0, 0L, 0L, false, false, false, true, false, true, true, 1,
            false));
  }

  /**
   * Registers a retry-capable engine using JUnit Platform's default {@code
   * OpenTest4JAwareThrowableCollector} whose test throws a subclass of JUnit 4's {@link
   * AssumptionViolatedException} (classified as {@code FAILED} by the engine).
   */
  public static TestRetryEngine withLegacyAssumptionSubclassFailure(String version) {
    String engineId = "custom-legacy-assumption-subclass-" + UUID.randomUUID();
    return registerLeafRetryFactory(
        new TestRetryEngine(
            engineId, version, 0, 0, 0L, 0L, false, false, false, false, true, false, true, 1,
            false));
  }

  /**
   * Registers a retry-capable engine whose own {@code ThrowableCollector} classifies {@link
   * TestAbortedException} as a failure (only {@link CustomEngineAbortException} is an abort).
   */
  public static TestRetryEngine withTestAbortedClassifiedAsFailure(
      String version, long testDelayMillis) {
    String engineId = "custom-test-aborted-failure-" + UUID.randomUUID();
    return registerLeafRetryFactory(
        new TestRetryEngine(
            engineId,
            version,
            0,
            0,
            0L,
            testDelayMillis,
            false,
            false,
            true,
            false,
            false,
            false,
            true,
            1,
            false));
  }

  private static TestRetryEngine registerLeafRetryFactory(TestRetryEngine engine) {
    RetryDescriptorFactories.register(
        engine.engineId,
        new RetryDescriptorFactory() {
          @Override
          public boolean canCopy(TestDescriptor original) {
            engine.canCopyCalls.incrementAndGet();
            return original instanceof Leaf;
          }

          @Override
          public TestDescriptor copy(TestDescriptor original, UniqueId newId) {
            engine.copyCalls.incrementAndGet();
            return engine.new Leaf(newId, ((Leaf) original).methodName);
          }
        });
    return engine;
  }

  /**
   * Registers an engine with one failing-snapshot leaf followed by {@code supportedLeafCount}
   * supported leaves to verify that a first snapshot failure does not consume EFD allowances.
   */
  public static TestRetryEngine withFailingSnapshotThenSupportedLeaves(
      String version, int supportedLeafCount) {
    String engineId = "custom-mixed-snapshot-" + UUID.randomUUID();
    TestRetryEngine engine =
        new TestRetryEngine(engineId, version, 0, true, supportedLeafCount, true);
    RetryDescriptorFactories.register(
        engineId,
        new RetryDescriptorFactory() {
          @Override
          public boolean canCopy(TestDescriptor original) {
            engine.canCopyCalls.incrementAndGet();
            return original instanceof FailingSnapshotLeaf || original instanceof Leaf;
          }

          @Override
          public TestDescriptor copy(TestDescriptor original, UniqueId newId) {
            engine.copyCalls.incrementAndGet();
            if (original instanceof Leaf) {
              return engine.new Leaf(newId, ((Leaf) original).methodName);
            }
            return null;
          }
        });
    return engine;
  }

  @Override
  public void close() {
    if (registeredFactory) {
      RetryDescriptorFactories.unregister(engineId);
    }
  }

  @Override
  public String getId() {
    return engineId;
  }

  @Override
  public Optional<String> getVersion() {
    return Optional.ofNullable(version);
  }

  @Override
  public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId id) {
    TestDescriptor root = new EngineDescriptor(id, engineId);
    TestDescriptor suite =
        new AbstractTestDescriptor(
            id.append("class", getClass().getName()), "suite", ClassSource.from(getClass())) {
          @Override
          public Type getType() {
            return Type.CONTAINER;
          }
        };
    root.addChild(suite);
    if (includeFailingSnapshotLeaf) {
      suite.addChild(
          new FailingSnapshotLeaf(suite.getUniqueId().append("method", "failingSnapshotTest")));
    }
    if (leafCount == 1 && !includeFailingSnapshotLeaf) {
      suite.addChild(new Leaf(suite.getUniqueId().append("method", "test"), "test"));
    } else {
      for (int i = 0; i < leafCount; i++) {
        String methodName = "test" + i;
        suite.addChild(new Leaf(suite.getUniqueId().append("method", methodName), methodName));
      }
    }
    return root;
  }

  @Override
  protected ThrowableCollector.Factory createThrowableCollectorFactory(ExecutionRequest request) {
    if (customEngineFailsOnTestAborted) {
      return () -> new ThrowableCollector(t -> t instanceof CustomEngineAbortException);
    }
    if (customEngineAbortOnFirst || customEngineAbortOnSecond) {
      return () ->
          new ThrowableCollector(
              t -> t instanceof CustomEngineAbortException || t instanceof TestAbortedException);
    }
    return super.createThrowableCollectorFactory(request);
  }

  @Override
  protected EngineExecutionContext createExecutionContext(ExecutionRequest request) {
    return new EngineExecutionContext() {};
  }

  public void test() {
    executions++;
    if (testDelayMillis > 0L) {
      try {
        Thread.sleep(testDelayMillis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (customEngineFailsOnTestAborted) {
      throw new TestAbortedException("engine treats TestAbortedException as failure");
    }
    if (legacyAssumptionExactSkip) {
      throw new AssumptionViolatedException("legacy assumption skip");
    }
    if (legacyAssumptionSubclassFailure) {
      throw new LegacyAssumptionSubclassException("legacy assumption subclass failure");
    }
    if (customEngineAbortOnFirst && executions == 1) {
      throw new CustomEngineAbortException("engine-defined abort");
    }
    if (customEngineAbortOnFirst && executions > 1) {
      throw new TestAbortedException("retry aborted");
    }
    if (customEngineAbortOnSecond && executions == 2) {
      throw new CustomEngineAbortException("engine-defined retry abort");
    }
    if (passCountBeforeFail > 0 ? executions > passCountBeforeFail : executions <= failCount) {
      throw new AssertionError("test body failed");
    }
  }

  public void test0() {
    test();
  }

  public void test1() {
    test();
  }

  public void failingSnapshotTest() {
    failingSnapshotExecutions++;
    test();
  }

  private final class Leaf extends AbstractTestDescriptor implements Node<EngineExecutionContext> {
    private final String methodName;

    Leaf(UniqueId id, String methodName) {
      super(id, methodName, MethodSource.from(TestRetryEngine.class.getName(), methodName));
      this.methodName = methodName;
    }

    @Override
    public Type getType() {
      return Type.TEST;
    }

    @Override
    public EngineExecutionContext prepare(EngineExecutionContext context) throws Exception {
      if (prepareDelayMillis > 0L) {
        Thread.sleep(prepareDelayMillis);
      }
      return context;
    }

    @Override
    public SkipResult shouldBeSkipped(EngineExecutionContext context) {
      return SkipResult.doNotSkip();
    }

    @Override
    public EngineExecutionContext execute(
        EngineExecutionContext context, DynamicTestExecutor executor) {
      supportedLeafExecutions++;
      test();
      return context;
    }

    @Override
    public void cleanUp(EngineExecutionContext context) {
      if (cleanupFailure) {
        throw new IllegalStateException("cleanup failed after assumption");
      }
    }
  }

  private final class FailingSnapshotLeaf extends AbstractTestDescriptor
      implements Node<EngineExecutionContext> {
    FailingSnapshotLeaf(UniqueId id) {
      super(
          id,
          "failingSnapshotTest",
          MethodSource.from(TestRetryEngine.class.getName(), "failingSnapshotTest"));
    }

    @Override
    public Type getType() {
      return Type.TEST;
    }

    @Override
    public SkipResult shouldBeSkipped(EngineExecutionContext context) {
      return SkipResult.doNotSkip();
    }

    @Override
    public EngineExecutionContext execute(
        EngineExecutionContext context, DynamicTestExecutor executor) {
      failingSnapshotTest();
      return context;
    }
  }
}
