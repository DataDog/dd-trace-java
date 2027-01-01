package datadog.trace.instrumentation.testng.execution;

import static java.lang.reflect.Proxy.newProxyInstance;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.execution.TestStatus;
import datadog.trace.civisibility.config.ExecutionsByDuration;
import datadog.trace.civisibility.events.NoOpTestEventsHandler;
import datadog.trace.civisibility.execution.AutoTestRetry;
import datadog.trace.civisibility.execution.EarlyFlakeDetection;
import datadog.trace.instrumentation.testng.TestEventsHandlerHolder;
import datadog.trace.instrumentation.testng.TracingListener;
import java.lang.ref.WeakReference;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.annotation.Nullable;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testng.ITestContext;
import org.testng.ITestResult;

class RetryAnalyzerTest {

  private static final class EqualFactoryInstance {
    @Override
    public boolean equals(Object o) {
      return o instanceof EqualFactoryInstance;
    }

    @Override
    public int hashCode() {
      return 1;
    }
  }

  private static final class CountingPolicyHandler
      extends NoOpTestEventsHandler<TestSuiteDescriptor, ITestResult> {
    private final Supplier<TestExecutionPolicy> policySupplier;
    final AtomicInteger policyRequests = new AtomicInteger();

    CountingPolicyHandler(Supplier<TestExecutionPolicy> policySupplier) {
      this.policySupplier = policySupplier;
    }

    static CountingPolicyHandler efd(boolean suppressFailures) {
      return new CountingPolicyHandler(() ->
          new EarlyFlakeDetection(
              singletonList(new ExecutionsByDuration(Long.MAX_VALUE, 2)), suppressFailures));
    }

    static CountingPolicyHandler atr(boolean suppressFailures) {
      AtomicInteger totalRetries = new AtomicInteger();
      return new CountingPolicyHandler(() -> new AutoTestRetry(2, suppressFailures, totalRetries));
    }

    @Override
    public TestExecutionPolicy executionPolicy(
        TestIdentifier test, TestSourceData source, Collection<String> tags) {
      policyRequests.incrementAndGet();
      return policySupplier.get();
    }
  }

  private static final Class<? extends ITestContext> TEST_CONTEXT_STUB_CLASS =
      createTestContextStubClass();

  @SuppressWarnings("unchecked")
  private static Class<? extends ITestContext> createTestContextStubClass() {
    String internalName = "datadog/trace/instrumentation/testng/execution/TestContextIdentityStub";
    ClassWriter cw = new ClassWriter(0);
    cw.visit(
        Opcodes.V1_8,
        Opcodes.ACC_PUBLIC,
        internalName,
        null,
        "java/lang/Object",
        new String[] {"org/testng/ITestContext"});
    MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(Opcodes.ALOAD, 0);
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(Opcodes.RETURN);
    init.visitMaxs(1, 1);
    init.visitEnd();
    cw.visitEnd();
    byte[] bytecode = cw.toByteArray();
    ClassLoader loader =
        new ClassLoader(ITestContext.class.getClassLoader()) {
          Class<?> define() {
            return defineClass(internalName.replace('/', '.'), bytecode, 0, bytecode.length);
          }
        };
    try {
      return (Class<? extends ITestContext>)
          loader.getClass().getDeclaredMethod("define").invoke(loader);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("Failed to define ITestContext stub", e);
    }
  }

  private static ITestContext testContext() {
    try {
      return TEST_CONTEXT_STUB_CLASS.getDeclaredConstructor().newInstance();
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("Failed to instantiate ITestContext stub", e);
    }
  }

  private static ITestResult testResult(Object instance, String testName, Object... parameters) {
    return testResult(null, instance, testName, parameters);
  }

  private static ITestResult testResult(
      @Nullable ITestContext context, Object instance, String testName, Object... parameters) {
    return (ITestResult)
        newProxyInstance(
            ITestResult.class.getClassLoader(),
            new Class<?>[] {ITestResult.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "getTestContext":
                  return context;
                case "getInstance":
                  return instance;
                case "getInstanceName":
                  return "org.example.TestSuite";
                case "getName":
                  return testName;
                case "getParameters":
                  return parameters;
                default:
                  return null;
              }
            });
  }

  @Test
  void reusedAnalyzerClaimsSeparatePoliciesForDistinctParameterizedRows() {
    CountingPolicyHandler handler = CountingPolicyHandler.efd(false);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      ITestContext context = testContext();
      Object instance = new Object();
      RetryAnalyzer sharedAnalyzer = new RetryAnalyzer();

      ITestResult firstRow = testResult(context, instance, "test_dp", "first");
      sharedAnalyzer.createExecutionPolicy(firstRow);
      TestExecutionTracker firstTracker = sharedAnalyzer.getExecutionTracker();
      assertTrue(sharedAnalyzer.retry(firstRow));
      sharedAnalyzer.finishAttempt();

      ITestResult secondRow = testResult(context, instance, "test_dp", "second");
      sharedAnalyzer.createExecutionPolicy(secondRow);
      TestExecutionTracker secondTracker = sharedAnalyzer.getExecutionTracker();
      assertTrue(sharedAnalyzer.retry(secondRow));
      sharedAnalyzer.finishAttempt();

      assertEquals(2, handler.policyRequests.get());
      assertNotSame(firstTracker, secondTracker);
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }

  @Test
  void separateFactoryInstancesClaimSeparatePoliciesForSameTestIdentity() {
    CountingPolicyHandler handler = CountingPolicyHandler.efd(false);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      ITestContext context = testContext();
      EqualFactoryInstance firstInstance = new EqualFactoryInstance();
      EqualFactoryInstance secondInstance = new EqualFactoryInstance();

      ITestResult firstResult = testResult(context, firstInstance, "test_factory");
      RetryAnalyzer firstAnalyzer = new RetryAnalyzer();
      firstAnalyzer.createExecutionPolicy(firstResult);
      TestExecutionTracker firstTracker = firstAnalyzer.getExecutionTracker();
      assertTrue(firstAnalyzer.retry(firstResult));
      firstAnalyzer.finishAttempt();

      ITestResult secondResult = testResult(context, secondInstance, "test_factory");
      RetryAnalyzer secondAnalyzer = new RetryAnalyzer();
      secondAnalyzer.createExecutionPolicy(secondResult);
      TestExecutionTracker secondTracker = secondAnalyzer.getExecutionTracker();
      assertTrue(secondAnalyzer.retry(secondResult));
      secondAnalyzer.finishAttempt();

      assertEquals(2, handler.policyRequests.get());
      assertNotSame(firstTracker, secondTracker);
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void separateAnalyzersShareSingleEfdClaimForRepeatedTestIdentityOnSameInstance(
      boolean quarantined) {
    CountingPolicyHandler handler = CountingPolicyHandler.efd(quarantined);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      ITestContext context = testContext();
      Object sharedInstance = new Object();

      ITestResult firstRepetition = testResult(context, sharedInstance, "test_repeated");
      RetryAnalyzer firstAnalyzer = new RetryAnalyzer();
      firstAnalyzer.createExecutionPolicy(firstRepetition);
      assertTrue(firstAnalyzer.retry(firstRepetition));
      firstAnalyzer.finishAttempt();

      ITestResult secondRepetition = testResult(context, sharedInstance, "test_repeated");
      RetryAnalyzer secondAnalyzer = new RetryAnalyzer();
      secondAnalyzer.createExecutionPolicy(secondRepetition);
      assertFalse(secondAnalyzer.retry(secondRepetition));
      TestExecutionTracker.ExecutionOutcome secondOutcome =
          secondAnalyzer.getExecutionTracker().registerExecution(TestStatus.fail, 0L);
      secondAnalyzer.finishAttempt();

      assertEquals(1, handler.policyRequests.get());
      assertEquals(quarantined, secondOutcome.failureSuppressed());
      assertTrue(secondOutcome.lastExecution());
      assertEquals(quarantined ? TestStatus.pass : TestStatus.fail, secondOutcome.finalStatus());
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }

  @Test
  void nonEfdPoliciesRetryAcrossPooledAnalyzersOnSameInstance() {
    CountingPolicyHandler handler = CountingPolicyHandler.atr(false);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      ITestContext context = testContext();
      Object sharedInstance = new Object();

      ITestResult firstRepetition = testResult(context, sharedInstance, "test_pooled_atr");
      RetryAnalyzer firstAnalyzer = new RetryAnalyzer();
      firstAnalyzer.createExecutionPolicy(firstRepetition);
      TestExecutionTracker firstTracker = firstAnalyzer.getExecutionTracker();
      firstTracker.registerExecution(TestStatus.fail, 0L);
      assertTrue(firstAnalyzer.retry(firstRepetition));
      firstAnalyzer.finishAttempt();

      ITestResult secondRepetition = testResult(context, sharedInstance, "test_pooled_atr");
      RetryAnalyzer secondAnalyzer = new RetryAnalyzer();
      secondAnalyzer.createExecutionPolicy(secondRepetition);
      TestExecutionTracker secondTracker = secondAnalyzer.getExecutionTracker();
      secondTracker.registerExecution(TestStatus.fail, 0L);
      assertTrue(secondAnalyzer.retry(secondRepetition));
      secondAnalyzer.finishAttempt();

      assertEquals(2, handler.policyRequests.get());
      assertNotSame(firstTracker, secondTracker);
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }

  @Test
  void separateTestContextsIsolateAndReleasePolicyClaimsAcrossRunners() {
    // Models two TestNG runners constructed before either executes (sharing TEST_EVENTS_HANDLER)
    // that run the same factory-provided test instance in distinct ITestContext instances.
    CountingPolicyHandler handler = CountingPolicyHandler.efd(false);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      ITestContext firstContext = testContext();
      ITestContext secondContext = testContext();
      Object sharedInstance = new Object();
      ITestResult firstRunnerResult = testResult(firstContext, sharedInstance, "test_shared");
      ITestResult secondRunnerResult = testResult(secondContext, sharedInstance, "test_shared");

      RetryAnalyzer firstRunnerAnalyzer = new RetryAnalyzer();
      firstRunnerAnalyzer.createExecutionPolicy(firstRunnerResult);
      assertTrue(firstRunnerAnalyzer.retry(firstRunnerResult));
      firstRunnerAnalyzer.finishAttempt();
      assertEquals(1, handler.policyRequests.get());

      // Second runner must claim its own policy even before the first runner finishes.
      RetryAnalyzer secondRunnerAnalyzer = new RetryAnalyzer();
      secondRunnerAnalyzer.createExecutionPolicy(secondRunnerResult);
      assertTrue(secondRunnerAnalyzer.retry(secondRunnerResult));
      secondRunnerAnalyzer.finishAttempt();
      assertEquals(2, handler.policyRequests.get());

      // Finishing the first runner clears only the first context's claims.
      TracingListener listener = new TracingListener();
      listener.onFinish(firstContext);

      RetryAnalyzer firstContextAgain = new RetryAnalyzer();
      firstContextAgain.createExecutionPolicy(firstRunnerResult);
      assertTrue(firstContextAgain.retry(firstRunnerResult));
      firstContextAgain.finishAttempt();
      assertEquals(3, handler.policyRequests.get());

      RetryAnalyzer secondContextRepeat = new RetryAnalyzer();
      secondContextRepeat.createExecutionPolicy(secondRunnerResult);
      assertFalse(secondContextRepeat.retry(secondRunnerResult));
      secondContextRepeat.finishAttempt();
      assertEquals(3, handler.policyRequests.get());
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }

  @Test
  void policyClaimsDoNotRetainCollectedTestInstancesOrContexts() {
    CountingPolicyHandler handler = CountingPolicyHandler.efd(false);
    TestEventsHandlerHolder.TEST_EVENTS_HANDLER = handler;
    try {
      WeakReference<Object> instanceRef = claimWithEphemeralInstance("test_ephemeral");
      WeakReference<ITestContext> contextRef = claimWithEphemeralContext("test_ephemeral_ctx");
      for (int attempt = 0;
          attempt < 20 && (instanceRef.get() != null || contextRef.get() != null);
          attempt++) {
        System.gc();
      }
      assertNull(instanceRef.get());
      assertNull(contextRef.get());

      // A null-instance claim for the same TestIdentifier must not collide with the collected key.
      ITestResult nullInstanceResult = testResult(null, "test_ephemeral");
      RetryAnalyzer nullInstanceAnalyzer = new RetryAnalyzer();
      nullInstanceAnalyzer.createExecutionPolicy(nullInstanceResult);
      assertTrue(nullInstanceAnalyzer.retry(nullInstanceResult));
      nullInstanceAnalyzer.finishAttempt();
      assertEquals(3, handler.policyRequests.get());
    } finally {
      TestEventsHandlerHolder.stop();
    }
  }

  private static WeakReference<Object> claimWithEphemeralInstance(String testName) {
    Object ephemeralInstance = new Object();
    WeakReference<Object> instanceRef = new WeakReference<>(ephemeralInstance);
    ITestResult result = testResult(ephemeralInstance, testName);
    RetryAnalyzer analyzer = new RetryAnalyzer();
    analyzer.createExecutionPolicy(result);
    assertTrue(analyzer.retry(result));
    analyzer.finishAttempt();
    return instanceRef;
  }

  private static WeakReference<ITestContext> claimWithEphemeralContext(String testName) {
    ITestContext ephemeralContext = testContext();
    WeakReference<ITestContext> contextRef = new WeakReference<>(ephemeralContext);
    ITestResult result = testResult(ephemeralContext, new Object(), testName);
    RetryAnalyzer analyzer = new RetryAnalyzer();
    analyzer.createExecutionPolicy(result);
    assertTrue(analyzer.retry(result));
    analyzer.finishAttempt();
    return contextRef;
  }
}
