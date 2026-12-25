package datadog.trace.instrumentation.junit5.execution;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.muzzle.Reference;
import datadog.trace.agent.tooling.muzzle.ReferenceProvider;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.execution.FinalizingExecutionTracker;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.instrumentation.junit5.TestDataFactory;
import datadog.trace.instrumentation.junit5.TestEventsHandlerHolder;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.support.hierarchical.EngineExecutionContext;
import org.junit.platform.engine.support.hierarchical.HierarchicalTestExecutorService;
import org.junit.platform.engine.support.hierarchical.ThrowableCollector;

@AutoService(InstrumenterModule.class)
public class JUnit5ExecutionInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public JUnit5ExecutionInstrumentation() {
    super("ci-visibility", "junit-5", "test-retry");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && Config.get().isCiVisibilityExecutionPoliciesEnabled();
  }

  @Override
  public String instrumentedType() {
    return "org.junit.platform.engine.support.hierarchical.NodeTestTask";
  }

  @Override
  public ReferenceProvider runtimeMuzzleReferences() {
    return new TestTaskHandle.MuzzleHelper();
  }

  @Override
  public Reference[] additionalMuzzleReferences() {
    List<Reference> additionalReferences = new ArrayList<>();
    additionalReferences.addAll(TestTaskHandle.MuzzleHelper.compileReferences());
    additionalReferences.add(
        new Reference.Builder("org.junit.platform.engine.support.hierarchical.NodeTestTask")
            .withMethod(new String[0], 0, "prepare", "V")
            .withMethod(new String[0], 0, "execute", "V")
            .build());
    return additionalReferences.toArray(new Reference[0]);
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor()
            .and(
                takesArgument(
                    3,
                    named(
                        "org.junit.platform.engine.support.hierarchical.ThrowableCollector$Factory"))),
        JUnit5ExecutionInstrumentation.class.getName() + "$BeforeTaskConstructor");
    transformer.applyAdvice(
        named("execute").and(takesNoArguments()),
        JUnit5ExecutionInstrumentation.class.getName() + "$ExecutionAdvice");
  }

  public static class BeforeTaskConstructor {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void replaceThrowableCollectorFactory(
        @Advice.Argument(value = 3, readOnly = false)
            ThrowableCollector.Factory throwableCollectorFactory) {
      if (!(throwableCollectorFactory instanceof ThrowableCollectorFactoryWrapper)) {
        throwableCollectorFactory = new ThrowableCollectorFactoryWrapper(throwableCollectorFactory);
      }
    }
  }

  public static class ExecutionAdvice {
    // This advice runs the original task. Suppressing exceptions here could execute it twice.
    @SuppressFBWarnings("NP_BOOLEAN_RETURN_NULL")
    @Advice.OnMethodEnter(skipOn = Boolean.class)
    public static Boolean execute(@Advice.This HierarchicalTestExecutorService.TestTask testTask) {

      if (CallDepthThreadLocalMap.getCallDepth(HierarchicalTestExecutorService.TestTask.class)
          != 0) {
        // nested call
        return null;
      }

      TestTaskHandle taskHandle = new TestTaskHandle(testTask);
      TestDescriptor testDescriptor = taskHandle.getTestDescriptor();
      if (testDescriptor.isContainer()) {
        // Parameterized tests have a container descriptor for the test case as a whole,
        // which contains a child descriptor for each set of parameters.
        // Below we are creating a TestIdentifier without the parameters,
        // so the identifier created from the container descriptor would be exactly the same
        // as the identifier created from any of the children.
        // Therefore, we need to filter out the container descriptors here.
        return null;
      }

      if (!TestDataFactory.shouldBeTraced(testDescriptor)) {
        return null;
      }

      String engineId = JUnitPlatformUtils.getEngineId(testDescriptor);
      TestFrameworkInstrumentation framework = JUnitPlatformUtils.engineIdToFramework(engineId);

      TestEventsHandler<TestDescriptor, TestDescriptor> handler =
          TestEventsHandlerHolder.HANDLERS.get(framework);
      if (handler == null) {
        // is possible when running tracer's instrumentation tests
        return null;
      }

      ThrowableCollector.Factory collectorFactory = taskHandle.getThrowableCollectorFactory();
      if (!(collectorFactory instanceof ThrowableCollectorFactoryWrapper)) {
        return null;
      }
      ThrowableCollectorFactoryWrapper factory =
          (ThrowableCollectorFactoryWrapper) collectorFactory;

      boolean descriptorRetriesSupported =
          !TestEventsHandlerHolder.isDescriptorSnapshotFailed(testDescriptor.getClass())
              && TestDescriptorHandle.canCopy(testDescriptor);
      boolean taskRetriesSupported = taskHandle.canCreateRetryTask();
      boolean retriesSupported = descriptorRetriesSupported && taskRetriesSupported;
      if (!retriesSupported) {
        RetrySupportTelemetry.reportUnsupportedRetries(
            engineId, descriptorRetriesSupported, taskRetriesSupported);
      }

      TestIdentifier testIdentifier = TestDataFactory.createTestIdentifier(testDescriptor);
      TestSourceData testSource = TestDataFactory.createTestSourceData(testDescriptor);
      Collection<String> testTags = JUnitPlatformUtils.getTags(testDescriptor);

      TestDescriptorHandle descriptorHandle = null;
      if (retriesSupported
          && TestDescriptorHandle.mayConsumeEarlyFlakeDetectionAllowance(
              handler, testIdentifier, testSource, testTags)) {
        // Validate the snapshot before executionPolicy() for new/modified tests so a failing
        // snapshot degrades with NoAutoRetry without consuming an EFD allowance, while ordinary
        // known unmodified tests skip snapshot allocation entirely when Regular applies.
        descriptorHandle = new TestDescriptorHandle(testDescriptor);
        if (!descriptorHandle.isValid()) {
          descriptorHandle = null;
          retriesSupported = false;
          TestEventsHandlerHolder.markDescriptorSnapshotFailed(testDescriptor.getClass());
          RetrySupportTelemetry.reportUnsupportedRetries(engineId, false, true);
        }
      }

      Collection<String> policyTags =
          retriesSupported ? testTags : TestDescriptorHandle.withNoAutoRetryTag(testTags);
      TestExecutionPolicy executionPolicy =
          handler.executionPolicy(testIdentifier, testSource, policyTags);
      if (!executionPolicy.applicable()) {
        return null;
      }

      if (retriesSupported && descriptorHandle == null) {
        // Defer snapshot creation until a policy actually applies so Regular tests avoid
        // per-test reflective descriptor construction / proxy allocation.
        descriptorHandle = new TestDescriptorHandle(testDescriptor);
        if (!descriptorHandle.isValid()) {
          descriptorHandle = null;
          TestEventsHandlerHolder.markDescriptorSnapshotFailed(testDescriptor.getClass());
          RetrySupportTelemetry.reportUnsupportedRetries(engineId, false, true);
          executionPolicy =
              handler.executionPolicy(
                  testIdentifier, testSource, TestDescriptorHandle.withNoAutoRetryTag(testTags));
          if (!executionPolicy.applicable()) {
            return null;
          }
        }
      }

      TestEventsHandlerHolder.setExecutionTracker(testDescriptor, executionPolicy);

      EngineExecutionContext parentContext = taskHandle.getParentContext();

      HierarchicalTestExecutorService.TestTask currentTask = testTask;
      TestDescriptor currentDescriptor = testDescriptor;
      int retryAttemptIdx = 0;
      TestEventsHandlerHolder.clearSuppressedFailure();
      try {
        while (true) {
          boolean suppressFailures = executionPolicy.suppressFailures();
          TestDescriptor nextRetryDescriptor = null;
          HierarchicalTestExecutorService.TestTask nextRetryTask = null;
          boolean preflightFailed = false;

          if (descriptorHandle != null) {
            /*
             * Preflight the next retry before executing the current attempt so that if retry
             * construction fails:
             * - non-quarantined failures are reported normally within this leaf task's lifecycle
             *   instead of being suppressed across the task boundary, and
             * - both suppressing and non-suppressing policies (such as EFD and Attempt to Fix)
             *   finalize the tracker before onTestFinish() records the last executed attempt.
             */
            Map<String, Object> suffix =
                singletonMap(
                    JUnitPlatformUtils.RETRY_DESCRIPTOR_ID_SUFFIX,
                    String.valueOf(retryAttemptIdx + 1));
            nextRetryDescriptor = descriptorHandle.withIdSuffix(suffix);
            if (nextRetryDescriptor != null) {
              nextRetryTask = taskHandle.createRetryTask(nextRetryDescriptor, parentContext);
            }
            if (nextRetryTask == null) {
              RetrySupportTelemetry.reportUnsupportedRetries(
                  engineId, nextRetryDescriptor != null, nextRetryDescriptor == null);
              nextRetryDescriptor = null;
              preflightFailed = true;
              if (retryAttemptIdx == 0) {
                executionPolicy =
                    handler.executionPolicy(
                        testIdentifier,
                        testSource,
                        TestDescriptorHandle.withNoAutoRetryTag(testTags));
                suppressFailures = executionPolicy.suppressFailures();
                TestEventsHandlerHolder.setExecutionTracker(currentDescriptor, executionPolicy);
              } else {
                if (suppressFailures) {
                  if (executionPolicy.suppressFailuresOnLastExecution()) {
                    suppressFailures = true;
                  } else {
                    TestExecutionPolicy noRetryPolicy =
                        handler.executionPolicy(
                            testIdentifier,
                            testSource,
                            TestDescriptorHandle.withNoAutoRetryTag(testTags));
                    suppressFailures = noRetryPolicy.suppressFailures();
                  }
                }
                TestEventsHandlerHolder.setExecutionTracker(
                    currentDescriptor,
                    FinalizingExecutionTracker.wrap(executionPolicy, suppressFailures));
              }
            }
          }

          if (!preflightFailed && suppressFailures) {
            factory.setExecutionPolicy(executionPolicy);
          } else {
            factory.setSuppressFailures(suppressFailures);
          }
          factory.clearCollector();
          TestEventsHandlerHolder.clearCurrentAttemptFailureSuppressed();

          CallDepthThreadLocalMap.incrementCallDepth(
              HierarchicalTestExecutorService.TestTask.class);
          try {
            currentTask.execute();
          } finally {
            CallDepthThreadLocalMap.decrementCallDepth(
                HierarchicalTestExecutorService.TestTask.class);
            factory.setSuppressFailures(false); // restore default behavior
            factory.clearCollector();
            TestEventsHandlerHolder.clearCurrentAttemptFailureSuppressed();
          }

          if (preflightFailed
              || !executionPolicy.applicable()
              || nextRetryDescriptor == null
              || nextRetryTask == null) {
            break;
          }

          retryAttemptIdx++;
          taskHandle.getListener().dynamicTestRegistered(nextRetryDescriptor);
          TestEventsHandlerHolder.setExecutionTracker(nextRetryDescriptor, executionPolicy);
          currentDescriptor = nextRetryDescriptor;
          currentTask = nextRetryTask;
        }
      } finally {
        TestEventsHandlerHolder.clearSuppressedFailure();
      }
      return Boolean.TRUE; // skip original method execution
    }
  }
}
