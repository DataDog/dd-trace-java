package datadog.trace.civisibility.events;

import static datadog.trace.agent.test.utils.TestContextStores.testContextStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.api.civisibility.DDTest;
import datadog.trace.api.civisibility.DDTestSuite;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.domain.TestContext;
import datadog.trace.api.civisibility.events.TestDescriptor;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.api.civisibility.telemetry.NoOpMetricCollector;
import datadog.trace.api.civisibility.telemetry.tag.SkipReason;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.domain.TestFrameworkModule;
import datadog.trace.civisibility.domain.TestFrameworkSession;
import datadog.trace.civisibility.domain.TestImpl;
import datadog.trace.civisibility.domain.TestSuiteImpl;
import datadog.trace.civisibility.execution.AttemptToFix;
import datadog.trace.civisibility.execution.Regular;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

class TestEventsHandlerImplTest {

  @TableTest({
    "scenario             | injectedSuites | injectedTests",
    "descriptor maps      | false          | false        ",
    "injected stores      | true           | true         ",
    "TestNG arrangement   | false          | true         ",
    "suite injection only | true           | false        "
  })
  void tracksLifecycleWithIndependentSuiteAndTestStorage(
      boolean injectedSuites, boolean injectedTests) {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    TestSuiteImpl suite = mock(TestSuiteImpl.class);
    TestImpl test = mock(TestImpl.class);
    when(session.testModuleStart("module", null)).thenReturn(module);
    when(module.testSuiteStart("suite", null, null, false, TestFrameworkInstrumentation.JUNIT4))
        .thenReturn(suite);
    when(suite.testStart("test", null, null, null)).thenReturn(test);
    when(test.getIdentifier()).thenReturn(new TestIdentifier("suite", "test", null));
    ContextStore<TestSuiteDescriptor, DDTestSuite> suiteContexts =
        injectedSuites ? testContextStore(TestSuiteDescriptor.class, DDTestSuite.class) : null;
    ContextStore<TestDescriptor, DDTest> testContexts =
        injectedTests ? testContextStore(TestDescriptor.class, DDTest.class) : null;
    TestEventsHandlerImpl<TestSuiteDescriptor, TestDescriptor> handler =
        new TestEventsHandlerImpl<>(
            NoOpMetricCollector.INSTANCE,
            () -> session,
            "module",
            false,
            suiteContexts,
            testContexts);
    TestSuiteDescriptor suiteKey = new TestSuiteDescriptor("suite", getClass());
    TestSuiteDescriptor suiteLookup =
        injectedSuites ? suiteKey : new TestSuiteDescriptor("suite", getClass());
    TestDescriptor testKey = new TestDescriptor("suite", getClass(), "test", null, null);
    TestDescriptor testLookup =
        injectedTests ? testKey : new TestDescriptor("suite", getClass(), "test", null, null);

    // A finish event without a matching start must be harmless.
    handler.onTestSuiteFinish(suiteLookup, null);
    startSuite(handler, suiteKey);
    handler.onTestStart(
        suiteLookup, testKey, "test", null, null, null, null, TestSourceData.UNKNOWN, null, null);
    if (suiteContexts != null) {
      assertSame(suite, suiteContexts.get(suiteKey));
    }
    if (testContexts != null) {
      assertSame(test, testContexts.get(testKey));
    }

    RuntimeException failure = new RuntimeException("failure");
    handler.onTestSuiteSkip(suiteLookup, "suite skip");
    handler.onTestSuiteFailure(suiteLookup, failure);
    handler.onTestSkip(testLookup, "test skip");
    handler.onTestFailure(testLookup, failure);
    handler.onTestFinish(testLookup, null, null);
    handler.onTestSuiteFinish(suiteLookup, null);

    // Later callbacks must not reach the completed test or suite.
    handler.onTestFailure(testLookup, failure);
    handler.onTestFinish(testLookup, null, null);
    handler.onTestSuiteFailure(suiteLookup, failure);
    handler.onTestSuiteFinish(suiteLookup, null);
    verify(suite).setSkipReason("suite skip");
    verify(suite).setErrorInfo(failure);
    verify(suite).end(null);
    verify(test).setSkipReason("test skip");
    verify(test).setErrorInfo(failure);
    verify(test).end(null);
    if (suiteContexts != null) {
      assertNull(suiteContexts.get(suiteKey));
    }
    if (testContexts != null) {
      assertNull(testContexts.get(testKey));
    }
    handler.close();
  }

  @Test
  void descriptorMapsAreOwnedByEachHandler() {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    TestSuiteImpl firstSuite = mock(TestSuiteImpl.class);
    TestSuiteImpl secondSuite = mock(TestSuiteImpl.class);
    when(session.testModuleStart("module", null)).thenReturn(module);
    when(module.testSuiteStart("suite", null, null, false, TestFrameworkInstrumentation.JUNIT4))
        .thenReturn(firstSuite, secondSuite);
    TestEventsHandlerImpl<Object, Object> first = handler(() -> session);
    TestEventsHandlerImpl<Object, Object> second = handler(() -> session);
    startSuite(first, new TestSuiteDescriptor("suite", getClass()));
    startSuite(second, new TestSuiteDescriptor("suite", getClass()));

    first.onTestSuiteFinish(new TestSuiteDescriptor("suite", getClass()), null);
    verify(firstSuite).end(null);
    verify(secondSuite, never()).end(null);
    second.onTestSuiteFinish(new TestSuiteDescriptor("suite", getClass()), null);
    verify(secondSuite).end(null);
    first.close();
    second.close();
  }

  @Test
  void doesNotCreateSessionWhenUnused() {
    AtomicInteger creations = new AtomicInteger();
    TestEventsHandlerImpl<Object, Object> handler =
        handler(() -> {
          creations.incrementAndGet();
          return mock(TestFrameworkSession.class);
        });

    handler.close();

    assertEquals(0, creations.get());
  }

  @Test
  void createsSessionAndModuleOnceAndClosesThem() {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    when(session.testModuleStart("module", null)).thenReturn(module);
    TestIdentifier test = new TestIdentifier("suite", "test", null);
    when(module.skipReason(test)).thenReturn(SkipReason.ITR);
    AtomicInteger creations = new AtomicInteger();
    TestEventsHandlerImpl<Object, Object> handler =
        handler(() -> {
          creations.incrementAndGet();
          return session;
        });

    assertSame(SkipReason.ITR, handler.skipReason(test));
    assertSame(SkipReason.ITR, handler.skipReason(test));
    handler.close();

    assertEquals(1, creations.get());
    verify(session).testModuleStart("module", null);
    verify(module).end(null);
    verify(session).end(null);
  }

  @Test
  void createsSessionImmediatelyWhenRequested() {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    when(session.testModuleStart("module", null)).thenReturn(module);
    AtomicInteger creations = new AtomicInteger();

    TestEventsHandlerImpl<Object, Object> handler =
        handler(
            () -> {
              creations.incrementAndGet();
              return session;
            },
            true);

    assertEquals(1, creations.get());
    handler.close();
    verify(module).end(null);
    verify(session).end(null);
  }

  @Test
  void excludedAttemptToFixAssignmentDoesNotProduceCompletionResult() {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    TestSuiteImpl suite = mock(TestSuiteImpl.class);
    TestImpl test = mock(TestImpl.class);
    TestIdentifier id = new TestIdentifier("suite", "test", null);
    when(session.testModuleStart("module", null)).thenReturn(module);
    when(module.testSuiteStart("suite", null, null, false, TestFrameworkInstrumentation.JUNIT4))
        .thenReturn(suite);
    when(suite.testStart("test", null, null, null)).thenReturn(test);
    when(test.getIdentifier()).thenReturn(id);
    when(test.getContext()).thenReturn(mock(TestContext.class));
    when(test.getStatus()).thenReturn(TestStatus.fail);
    when(module.isAttemptToFix(id)).thenReturn(true);
    TestEventsHandlerImpl<Object, Object> handler = handler(() -> session);
    Object suiteKey = new Object();
    Object testKey = new Object();
    startSuite(handler, suiteKey);
    handler.onTestStart(
        suiteKey,
        testKey,
        "test",
        null,
        null,
        null,
        Collections.emptyList(),
        TestSourceData.UNKNOWN,
        null,
        Regular.INSTANCE);
    handler.onTestFinish(testKey, null, Regular.INSTANCE);
    verify(test, never()).setTag(eq(Tags.TEST_TEST_MANAGEMENT_ATTEMPT_TO_FIX_PASSED), any());
  }

  @Test
  void executionPolicyOverloadDelegatesRetriesSupportedFlag() {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    TestIdentifier id = new TestIdentifier("suite", "test", null);
    when(session.testModuleStart("module", null)).thenReturn(module);
    when(module.executionPolicy(id, TestSourceData.UNKNOWN, Collections.emptyList(), false))
        .thenReturn(Regular.INSTANCE);

    TestEventsHandlerImpl<Object, Object> handler = handler(() -> session);
    assertSame(
        Regular.INSTANCE,
        handler.executionPolicy(id, TestSourceData.UNKNOWN, Collections.emptyList(), false));
    verify(module).executionPolicy(id, TestSourceData.UNKNOWN, Collections.emptyList(), false);
  }

  @Test
  void singleAttemptToFixTagsOnlyConclusiveFailure() {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    TestSuiteImpl suite = mock(TestSuiteImpl.class);
    TestImpl passingTest = mock(TestImpl.class);
    TestImpl failingTest = mock(TestImpl.class);
    TestIdentifier id = new TestIdentifier("suite", "test", null);
    when(session.testModuleStart("module", null)).thenReturn(module);
    when(module.testSuiteStart("suite", null, null, false, TestFrameworkInstrumentation.JUNIT4))
        .thenReturn(suite);
    when(suite.testStart("test", null, null, null)).thenReturn(passingTest, failingTest);
    when(passingTest.getIdentifier()).thenReturn(id);
    when(passingTest.getContext()).thenReturn(mock(TestContext.class));
    when(passingTest.getStatus()).thenReturn(TestStatus.pass);
    when(failingTest.getIdentifier()).thenReturn(id);
    when(failingTest.getContext()).thenReturn(mock(TestContext.class));
    when(failingTest.getStatus()).thenReturn(TestStatus.fail);

    TestEventsHandlerImpl<Object, Object> handler = handler(() -> session);
    Object suiteKey = new Object();
    startSuite(handler, suiteKey);

    Object passKey = new Object();
    AttemptToFix passTracker = new AttemptToFix(3, false);
    handler.onTestStart(
        suiteKey,
        passKey,
        "test",
        null,
        null,
        null,
        Collections.emptyList(),
        TestSourceData.UNKNOWN,
        null,
        passTracker);
    handler.onTestFinish(passKey, null, passTracker);
    verify(passingTest, never()).setTag(eq(Tags.TEST_TEST_MANAGEMENT_ATTEMPT_TO_FIX_PASSED), any());

    Object failKey = new Object();
    AttemptToFix failTracker = new AttemptToFix(3, false);
    handler.onTestStart(
        suiteKey,
        failKey,
        "test",
        null,
        null,
        null,
        Collections.emptyList(),
        TestSourceData.UNKNOWN,
        null,
        failTracker);
    handler.onTestFinish(failKey, null, failTracker);
    verify(failingTest).setTag(Tags.TEST_TEST_MANAGEMENT_ATTEMPT_TO_FIX_PASSED, false);
  }

  @ParameterizedTest
  @ValueSource(strings = {"datadog_prevent_failure_suppression", "datadog_no_auto_retry"})
  void forcedRunReportingUsesExclusionDeclarations(String exclusion) {
    TestFrameworkSession session = mock(TestFrameworkSession.class);
    TestFrameworkModule module = mock(TestFrameworkModule.class);
    TestSuiteImpl suite = mock(TestSuiteImpl.class);
    TestImpl test = mock(TestImpl.class);
    TestIdentifier id = new TestIdentifier("suite", "test", null);
    TestSourceData source = new TestSourceData(getClass(), null);
    Collection<String> categories = Arrays.asList("datadog_itr_unskippable", exclusion);
    when(session.testModuleStart("module", null)).thenReturn(module);
    when(module.testSuiteStart("suite", null, null, false, TestFrameworkInstrumentation.JUNIT4))
        .thenReturn(suite);
    when(suite.testStart("test", null, null, null)).thenReturn(test);
    when(test.getIdentifier()).thenReturn(id);
    when(test.getContext()).thenReturn(mock(TestContext.class));
    when(module.skipReason(id))
        .thenReturn(
            exclusion.equals("datadog_prevent_failure_suppression") ? SkipReason.DISABLED : null);
    when(module.skipReason(id, source, categories)).thenReturn(SkipReason.ITR);
    TestEventsHandlerImpl<Object, Object> handler = handler(() -> session);
    Object suiteKey = new Object();
    startSuite(handler, suiteKey);
    handler.onTestStart(
        suiteKey,
        new Object(),
        "test",
        null,
        null,
        null,
        categories,
        source,
        null,
        Regular.INSTANCE);
    verify(test).setTag(Tags.TEST_ITR_FORCED_RUN, true);
  }

  private static <SuiteKey> void startSuite(
      TestEventsHandlerImpl<SuiteKey, ?> handler, SuiteKey suiteKey) {
    handler.onTestSuiteStart(
        suiteKey,
        "suite",
        null,
        null,
        null,
        null,
        false,
        TestFrameworkInstrumentation.JUNIT4,
        null);
  }

  private static TestEventsHandlerImpl<Object, Object> handler(
      Supplier<TestFrameworkSession> testSessionSupplier) {
    return handler(testSessionSupplier, false);
  }

  private static TestEventsHandlerImpl<Object, Object> handler(
      Supplier<TestFrameworkSession> testSessionSupplier, boolean eagerSessionStart) {
    return new TestEventsHandlerImpl<>(
        NoOpMetricCollector.INSTANCE, testSessionSupplier, "module", eagerSessionStart, null, null);
  }
}
