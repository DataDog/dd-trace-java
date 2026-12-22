package datadog.trace.agent.test.scopediag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.DDTraceId;
import java.lang.reflect.Method;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor.Invocation;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ScopeDiagnosticsExtensionTest {

  private static class FailingFixture {
    @BeforeAll
    static void failSuiteSetup() {}
  }

  @TrackScopeContinuations(disabledChecks = ScopeDiagnosticsCheck.LEAKED, reason = "fixture leak")
  private static class SelectiveFixture {
    @TrackScopeContinuations
    void enforceLeaks() {}

    void inheritExcludedLeaks() {}
  }

  @AfterEach
  void tearDown() {
    ScopeDiagnostics.reset();
  }

  @Test
  @SuppressWarnings("unchecked")
  void reportsPendingSuiteSetupBeforeStartingCleanupWindow() throws Throwable {
    ScopeDiagnosticsExtension extension = new ScopeDiagnosticsExtension();
    ExtensionContext context = mock(ExtensionContext.class);
    when(context.getTestClass()).thenReturn(Optional.of(FailingFixture.class));
    doReturn(FailingFixture.class).when(context).getRequiredTestClass();
    extension.beforeAll(context);

    Invocation<Void> harnessSetup = mock(Invocation.class);
    Method initAll = AbstractInstrumentationTest.class.getDeclaredMethod("initAll", TestInfo.class);
    extension.interceptBeforeAllMethod(harnessSetup, invocationContext(initAll), context);

    ContextContinuation continuation = Context.root().capture();
    ScopeDiagnostics.recordCapture(
        ScopeDiagnostics.recordingWindow(),
        continuation,
        DDTraceId.from(1),
        2,
        "suite.setup",
        (byte) 0);

    RuntimeException setupFailure = new RuntimeException("suite setup failed");
    Invocation<Void> failingSetup = mock(Invocation.class);
    doThrow(setupFailure).when(failingSetup).proceed();
    ReflectiveInvocationContext<Method> failingContext =
        invocationContext(FailingFixture.class.getDeclaredMethod("failSuiteSetup"));

    RuntimeException thrown =
        assertThrows(
            RuntimeException.class,
            () -> extension.interceptBeforeAllMethod(failingSetup, failingContext, context));

    assertSame(setupFailure, thrown);
    assertEquals(1, thrown.getSuppressed().length);
    assertInstanceOf(AssertionError.class, thrown.getSuppressed()[0]);
    assertNotNull(ScopeDiagnostics.recordingWindow(), "suite cleanup must use a fresh window");
    assertTrue(ScopeDiagnostics.report().records().isEmpty());

    continuation.release();
  }

  @Test
  @SuppressWarnings("unchecked")
  void appliesClassConfigurationToSuiteFixtures() throws Throwable {
    ScopeDiagnosticsExtension extension = new ScopeDiagnosticsExtension();
    ExtensionContext context = selectiveContext("enforceLeaks");
    extension.beforeAll(context);

    Invocation<Void> harnessSetup = mock(Invocation.class);
    Method initAll = AbstractInstrumentationTest.class.getDeclaredMethod("initAll", TestInfo.class);
    extension.interceptBeforeAllMethod(harnessSetup, invocationContext(initAll), context);
    recordLeak();

    // Suite setup uses the class exclusion even when the test method enforces leaks.
    extension.beforeEach(context);
    extension.afterEach(context);
    recordLeak();

    Invocation<Void> harnessCleanup = mock(Invocation.class);
    extension.interceptAfterAllMethod(
        harnessCleanup,
        invocationContext(AbstractInstrumentationTest.class.getDeclaredMethod("tearDownAll")),
        context);
  }

  @ParameterizedTest
  @ValueSource(strings = {"enforceLeaks", "inheritExcludedLeaks"})
  void appliesMethodConfigurationToTestFindings(String methodName) throws Exception {
    ScopeDiagnosticsExtension extension = new ScopeDiagnosticsExtension();
    ExtensionContext context = selectiveContext(methodName);
    extension.beforeAll(context);
    extension.beforeEach(context);
    recordLeak();

    if (methodName.equals("enforceLeaks")) {
      assertThrows(AssertionError.class, () -> extension.afterEach(context));
    } else {
      extension.afterEach(context);
    }
  }

  @SuppressWarnings("unchecked")
  private static ReflectiveInvocationContext<Method> invocationContext(Method method) {
    ReflectiveInvocationContext<Method> context = mock(ReflectiveInvocationContext.class);
    when(context.getExecutable()).thenReturn(method);
    return context;
  }

  private static ExtensionContext selectiveContext(String methodName) throws Exception {
    Method method = SelectiveFixture.class.getDeclaredMethod(methodName);
    ExtensionContext context = mock(ExtensionContext.class);
    when(context.getTestClass()).thenReturn(Optional.of(SelectiveFixture.class));
    doReturn(SelectiveFixture.class).when(context).getRequiredTestClass();
    when(context.getElement()).thenReturn(Optional.of(method));
    return context;
  }

  private static void recordLeak() {
    ContextContinuation continuation = Context.root().capture();
    ScopeDiagnostics.recordCapture(
        ScopeDiagnostics.recordingWindow(),
        continuation,
        DDTraceId.from(1),
        2,
        "fixture",
        (byte) 0);
    // The diagnostic is recorded explicitly; release the real continuation to avoid a resource
    // leak.
    continuation.release();
  }
}
