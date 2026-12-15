package datadog.trace.civisibility.events;

import static datadog.trace.api.civisibility.execution.TestAutomationExclusion.NO_AUTO_RETRY;
import static datadog.trace.api.civisibility.execution.TestAutomationExclusion.PREVENT_FAILURE_SUPPRESSION;

import datadog.json.JsonWriter;
import datadog.trace.api.DisableTestTrace;
import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.DDTest;
import datadog.trace.api.civisibility.DDTestSuite;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.execution.ExecutionAggregation;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.api.civisibility.telemetry.tag.EventType;
import datadog.trace.api.civisibility.telemetry.tag.RetryReason;
import datadog.trace.api.civisibility.telemetry.tag.SkipReason;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.domain.TestFrameworkModule;
import datadog.trace.civisibility.domain.TestFrameworkSession;
import datadog.trace.civisibility.domain.TestImpl;
import datadog.trace.civisibility.domain.TestSuiteImpl;
import datadog.trace.civisibility.execution.AttemptToFix;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TestEventsHandlerImpl<SuiteKey, TestKey>
    implements TestEventsHandler<SuiteKey, TestKey> {

  private static final Logger log = LoggerFactory.getLogger(TestEventsHandlerImpl.class);

  private final CiVisibilityMetricCollector metricCollector;
  private final Supplier<TestFrameworkSession> testSessionSupplier;
  private final String moduleName;
  // Each association uses either an injected store or a handler-owned descriptor map.
  private final ContextStore<SuiteKey, DDTestSuite> injectedSuiteStore;
  private final Map<SuiteKey, TestSuiteImpl> handlerSuiteStore;
  private final ContextStore<TestKey, DDTest> injectedTestStore;
  private final Map<TestKey, TestImpl> handlerTestStore;
  private TestFrameworkSession testSession;
  private volatile TestFrameworkModule testModule;

  public TestEventsHandlerImpl(
      CiVisibilityMetricCollector metricCollector,
      Supplier<TestFrameworkSession> testSessionSupplier,
      String moduleName,
      boolean eagerSessionStart,
      @Nullable ContextStore<SuiteKey, DDTestSuite> suiteStore,
      @Nullable ContextStore<TestKey, DDTest> testStore) {
    this.metricCollector = metricCollector;
    this.testSessionSupplier = testSessionSupplier;
    this.moduleName = moduleName;
    this.injectedSuiteStore = suiteStore;
    this.handlerSuiteStore = suiteStore == null ? new ConcurrentHashMap<>() : null;
    this.injectedTestStore = testStore;
    this.handlerTestStore = testStore == null ? new ConcurrentHashMap<>() : null;
    if (eagerSessionStart) {
      getOrCreateTestModule();
    }
  }

  private TestSuiteImpl getSuite(SuiteKey key) {
    return injectedSuiteStore != null
        ? (TestSuiteImpl) injectedSuiteStore.get(key)
        : handlerSuiteStore.get(key);
  }

  private void putSuite(SuiteKey key, TestSuiteImpl suite) {
    if (injectedSuiteStore != null) {
      injectedSuiteStore.put(key, suite);
    } else {
      handlerSuiteStore.put(key, suite);
    }
  }

  private TestSuiteImpl removeSuite(SuiteKey key) {
    return injectedSuiteStore != null
        ? (TestSuiteImpl) injectedSuiteStore.remove(key)
        : handlerSuiteStore.remove(key);
  }

  private TestImpl getTest(TestKey key) {
    return injectedTestStore != null
        ? (TestImpl) injectedTestStore.get(key)
        : handlerTestStore.get(key);
  }

  private void putTest(TestKey key, TestImpl test) {
    if (injectedTestStore != null) {
      injectedTestStore.put(key, test);
    } else {
      handlerTestStore.put(key, test);
    }
  }

  private TestImpl removeTest(TestKey key) {
    return injectedTestStore != null
        ? (TestImpl) injectedTestStore.remove(key)
        : handlerTestStore.remove(key);
  }

  private TestFrameworkModule getOrCreateTestModule() {
    TestFrameworkModule current = testModule;
    if (current == null) {
      synchronized (this) {
        current = testModule;
        if (current == null) {
          testSession = testSessionSupplier.get();
          testModule = current = testSession.testModuleStart(moduleName, null);
        }
      }
    }
    return current;
  }

  private static boolean skipTrace(final Class<?> testClass) {
    return testClass != null && testClass.getAnnotation(DisableTestTrace.class) != null;
  }

  @Override
  public void onTestSuiteStart(
      final SuiteKey descriptor,
      final String testSuiteName,
      final @Nullable String testFramework,
      final @Nullable String testFrameworkVersion,
      final @Nullable Class<?> testClass,
      final @Nullable Collection<String> categories,
      boolean parallelized,
      TestFrameworkInstrumentation instrumentation,
      @Nullable Long startTime) {
    TestFrameworkModule testModule = getOrCreateTestModule();
    if (skipTrace(testClass)) {
      return;
    }

    TestSuiteImpl testSuite =
        testModule.testSuiteStart(
            testSuiteName, testClass, startTime, parallelized, instrumentation);

    if (testFramework != null) {
      testSuite.setTag(Tags.TEST_FRAMEWORK, testFramework);
      if (testFrameworkVersion != null) {
        testSuite.setTag(Tags.TEST_FRAMEWORK_VERSION, testFrameworkVersion);
      }
    }
    if (categories != null && !categories.isEmpty()) {
      testSuite.setTag(Tags.TEST_TRAITS, getTestTraits(categories));
    }

    putSuite(descriptor, testSuite);
  }

  private String getTestTraits(Collection<String> categories) {
    try (JsonWriter writer = new JsonWriter()) {
      writer.beginObject().name("category").beginArray();
      for (String category : categories) {
        writer.value(category);
      }
      writer.endArray().endObject();
      return writer.toString();
    }
  }

  @Override
  public void onTestSuiteFinish(SuiteKey descriptor, @Nullable Long endTime) {
    getOrCreateTestModule();
    if (skipTrace(descriptor.getClass())) {
      return;
    }

    TestSuiteImpl testSuite = removeSuite(descriptor);
    if (testSuite == null) {
      log.debug("Ignoring finish event, could not find test suite {}", descriptor);
      return;
    }
    testSuite.end(endTime);
  }

  @Override
  public void onTestSuiteSkip(SuiteKey descriptor, @Nullable String reason) {
    getOrCreateTestModule();
    TestSuiteImpl testSuite = getSuite(descriptor);
    if (testSuite == null) {
      log.debug("Ignoring skip event, could not find test suite {}", descriptor);
      return;
    }
    testSuite.setSkipReason(reason);
  }

  @Override
  public void onTestSuiteFailure(SuiteKey descriptor, @Nullable Throwable throwable) {
    getOrCreateTestModule();
    TestSuiteImpl testSuite = getSuite(descriptor);
    if (testSuite == null) {
      log.debug("Ignoring fail event, could not find test suite {}", descriptor);
      return;
    }
    testSuite.setErrorInfo(throwable);
  }

  @Override
  public void onTestStart(
      final SuiteKey suiteDescriptor,
      final TestKey descriptor,
      final String testName,
      final @Nullable String testFramework,
      final @Nullable String testFrameworkVersion,
      final @Nullable String testParameters,
      final @Nullable Collection<String> categories,
      final @Nonnull TestSourceData testSourceData,
      final @Nullable Long startTime,
      final @Nullable TestExecutionTracker testExecutionTracker) {
    TestFrameworkModule testModule = getOrCreateTestModule();
    if (skipTrace(testSourceData.getTestClass())) {
      return;
    }

    TestSuiteImpl testSuite = getSuite(suiteDescriptor);
    if (testSuite == null) {
      throw new IllegalStateException(
          "Could not find test suite with descriptor "
              + suiteDescriptor
              + "; test descriptor: "
              + descriptor);
    }

    TestImpl test =
        testSuite.testStart(testName, testParameters, testSourceData.getTestMethod(), startTime);

    if (NO_AUTO_RETRY.isDeclared(testSourceData, categories)) {
      test.setTag(Tags.TEST_TEST_MANAGEMENT_NO_AUTO_RETRY, true);
    }
    if (PREVENT_FAILURE_SUPPRESSION.isDeclared(testSourceData, categories)) {
      test.setTag(Tags.TEST_TEST_MANAGEMENT_PREVENT_FAILURE_SUPPRESSION, true);
    }

    TestIdentifier thisTest = test.getIdentifier();
    if (testModule.isNew(thisTest)) {
      test.setTag(Tags.TEST_IS_NEW, true);
    }

    if (testModule.isModified(testSourceData)) {
      test.setTag(Tags.TEST_IS_MODIFIED, true);
    }

    if (testModule.isQuarantined(thisTest)) {
      test.setTag(Tags.TEST_TEST_MANAGEMENT_IS_QUARANTINED, true);
    }

    if (testModule.isDisabled(thisTest)) {
      test.setTag(Tags.TEST_TEST_MANAGEMENT_IS_TEST_DISABLED, true);
    }

    if (testModule.isAttemptToFix(thisTest)) {
      test.setTag(Tags.TEST_TEST_MANAGEMENT_IS_ATTEMPT_TO_FIX, true);
    }

    if (testExecutionTracker != null) {
      test.getContext().set(TestExecutionTracker.class, testExecutionTracker);
    }

    if (testFramework != null) {
      test.setTag(Tags.TEST_FRAMEWORK, testFramework);
      if (testFrameworkVersion != null) {
        test.setTag(Tags.TEST_FRAMEWORK_VERSION, testFrameworkVersion);
      }
    }
    if (testParameters != null) {
      test.setTag(Tags.TEST_PARAMETERS, testParameters);
    }
    if (testSourceData.getTestMethodName() != null && testSourceData.getTestMethod() != null) {
      test.setTag(
          Tags.TEST_SOURCE_METHOD,
          testSourceData.getTestMethodName()
              + Type.getMethodDescriptor(testSourceData.getTestMethod()));
    }
    if (categories != null && !categories.isEmpty()) {
      test.setTag(Tags.TEST_TRAITS, getTestTraits(categories));

      for (String category : categories) {
        if (category.endsWith(CIConstants.Tags.ITR_UNSKIPPABLE_TAG)) {
          test.setTag(Tags.TEST_ITR_UNSKIPPABLE, true);
          metricCollector.add(CiVisibilityCountMetric.ITR_UNSKIPPABLE, 1, EventType.TEST);

          if (testModule.skipReason(thisTest, testSourceData, categories) == SkipReason.ITR) {
            test.setTag(Tags.TEST_ITR_FORCED_RUN, true);
            metricCollector.add(CiVisibilityCountMetric.ITR_FORCED_RUN, 1, EventType.TEST);
          }
          break;
        }
      }
    }

    putTest(descriptor, test);
  }

  @Override
  public void onTestSkip(TestKey descriptor, @Nullable String reason) {
    getOrCreateTestModule();
    TestImpl test = getTest(descriptor);
    if (test == null) {
      log.debug("Ignoring skip event, could not find test {}}", descriptor);
      return;
    }
    test.setSkipReason(reason);
  }

  @Override
  public void onTestFailure(TestKey descriptor, @Nullable Throwable throwable) {
    getOrCreateTestModule();
    TestImpl test = getTest(descriptor);
    if (test == null) {
      log.debug("Ignoring fail event, could not find test {}", descriptor);
      return;
    }
    test.setErrorInfo(throwable);
  }

  @Override
  public void onTestFinish(
      TestKey descriptor,
      @Nullable Long endTime,
      @Nullable TestExecutionTracker testExecutionTracker) {
    TestFrameworkModule testModule = getOrCreateTestModule();
    TestImpl test = removeTest(descriptor);
    if (test == null) {
      log.debug("Ignoring finish event, could not find test {}", descriptor);
      return;
    }

    TestStatus testStatus = test.getStatus() != null ? test.getStatus() : TestStatus.skip;

    if (testExecutionTracker != null) {
      TestExecutionTracker.ExecutionOutcome outcome =
          testExecutionTracker.registerExecution(testStatus, test.getDuration(endTime));

      RetryReason retryReason = outcome.retryReason();
      if (retryReason != null) {
        test.setTag(Tags.TEST_IS_RETRY, true);
        test.setTag(Tags.TEST_RETRY_REASON, retryReason);
      }

      if (outcome.failureSuppressed()) {
        test.setTag(Tags.TEST_FAILURE_SUPPRESSED, true);
      }

      if (outcome.lastExecution()) {
        test.setTag(Tags.TEST_FINAL_STATUS, outcome.finalStatus());

        if (retryReason != null && outcome.aggregation() == ExecutionAggregation.ONLY_FAILED) {
          test.setTag(Tags.TEST_HAS_FAILED_ALL_RETRIES, true);
        }

        if (testExecutionTracker instanceof AttemptToFix
            && ((AttemptToFix) testExecutionTracker).hasConclusiveResult()) {
          test.setTag(
              Tags.TEST_TEST_MANAGEMENT_ATTEMPT_TO_FIX_PASSED,
              outcome.aggregation() == ExecutionAggregation.ONLY_PASSED);
        }
      }
    } else {
      test.setTag(Tags.TEST_FINAL_STATUS, testStatus);
    }

    test.end(endTime);
  }

  @Override
  public void onTestIgnore(
      final SuiteKey suiteDescriptor,
      final TestKey testDescriptor,
      final String testName,
      final @Nullable String testFramework,
      final @Nullable String testFrameworkVersion,
      final @Nullable String testParameters,
      final @Nullable Collection<String> categories,
      @Nonnull TestSourceData testSourceData,
      final @Nullable String reason,
      @Nullable TestExecutionTracker testExecutionTracker) {
    onTestStart(
        suiteDescriptor,
        testDescriptor,
        testName,
        testFramework,
        testFrameworkVersion,
        testParameters,
        categories,
        testSourceData,
        null,
        testExecutionTracker);
    onTestSkip(testDescriptor, reason);
    onTestFinish(testDescriptor, null, testExecutionTracker);
  }

  @Override
  @Nonnull
  public TestExecutionPolicy executionPolicy(
      TestIdentifier test, TestSourceData testSource, Collection<String> testTags) {
    return getOrCreateTestModule().executionPolicy(test, testSource, testTags);
  }

  @Override
  @Nonnull
  public TestExecutionPolicy executionPolicy(
      TestIdentifier test,
      TestSourceData testSource,
      Collection<String> testTags,
      boolean retriesSupported) {
    return getOrCreateTestModule().executionPolicy(test, testSource, testTags, retriesSupported);
  }

  @Override
  public int executionPriority(@Nullable TestIdentifier test, @Nonnull TestSourceData testSource) {
    return getOrCreateTestModule().executionPriority(test, testSource);
  }

  @Nullable
  @Override
  public SkipReason skipReason(
      TestIdentifier test, TestSourceData source, Collection<String> tags) {
    return getOrCreateTestModule().skipReason(test, source, tags);
  }

  @Nullable
  @Override
  public SkipReason skipReason(TestIdentifier test) {
    return getOrCreateTestModule().skipReason(test);
  }

  @Override
  public void close() {
    TestFrameworkModule current = testModule;
    if (current != null) {
      current.end(null);
      testSession.end(null);
    }
  }
}
