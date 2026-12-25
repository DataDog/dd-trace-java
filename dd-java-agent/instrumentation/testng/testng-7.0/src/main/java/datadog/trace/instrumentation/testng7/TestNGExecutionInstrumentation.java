package datadog.trace.instrumentation.testng7;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.declaresMethod;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.instrumentation.testng.TestNGUtils;
import datadog.trace.instrumentation.testng.TracingListener;
import datadog.trace.instrumentation.testng.execution.RetryAnalyzer;
import java.util.Collections;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.testng.IRetryAnalyzer;
import org.testng.ITestListener;
import org.testng.ITestResult;
import org.testng.internal.ITestResultNotifier;
import org.testng.internal.TestListenerHelper;

@AutoService(InstrumenterModule.class)
public class TestNGExecutionInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public TestNGExecutionInstrumentation() {
    super("ci-visibility", "testng", "test-retry");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && Config.get().isCiVisibilityExecutionPoliciesEnabled();
  }

  @Override
  public String instrumentedType() {
    return "org.testng.internal.invokers.TestInvoker";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("shouldRetryTestMethod")
            .and(takesArguments(4))
            .and(takesArgument(1, named("org.testng.ITestResult"))),
        TestNGExecutionInstrumentation.class.getName() + "$ExecutionAdvice");

    ElementMatcher.Junction<MethodDescription> twoArgRunTestResultListener =
        named("runTestResultListener")
            .and(takesArguments(2))
            .and(takesArgument(1, named("org.testng.ITestResult")));

    transformer.applyAdvice(
        named("runTestResultListener")
            .and(takesArguments(1))
            .and(takesArgument(0, named("org.testng.ITestResult")))
            // TestNG 7.13+ delegates the 1-arg overload to the 2-arg overload
            .and(isDeclaredBy(not(declaresMethod(twoArgRunTestResultListener)))),
        TestNGExecutionInstrumentation.class.getName() + "$ModifyStatusAdvice");

    transformer.applyAdvice(
        twoArgRunTestResultListener,
        TestNGExecutionInstrumentation.class.getName() + "$ModifyStatusTwoArgsAdvice");
  }

  public static class ExecutionAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void alignBeforeRetry(
        @Advice.FieldValue(value = "m_notifier") final ITestResultNotifier resultNotifier,
        @Advice.Argument(1) final ITestResult result,
        @Advice.Argument(3) final Object statusHolder) {
      IRetryAnalyzer retryAnalyzer = TestNGUtils.getRetryAnalyzer(result);
      if (retryAnalyzer instanceof RetryAnalyzer) {
        // If DD's retry analyzer is used, create the execution history and report the test result
        // beforehand to the tracing listener to align execution ordering with other frameworks.
        // Also avoids TestNG marking retried tests as skipped
        RetryAnalyzer ddRetryAnalyzer = (RetryAnalyzer) retryAnalyzer;
        ddRetryAnalyzer.createExecutionPolicy(result);

        ITestListener tracingListener = null;
        for (ITestListener listener : resultNotifier.getTestListeners()) {
          if (listener instanceof TracingListener) {
            tracingListener = listener;
          }
        }

        // On TestNG 7.5.x, considerExceptions() resolves SkipException into StatusHolder.status
        // before handleInvocationResult() updates result.getStatus(). Align the status temporarily
        // so the tracing listener and RetryAnalyzer register the resolved outcome.
        int originalStatus = result.getStatus();
        int resolvedStatus = TestNGUtils.getResolvedStatus(result, statusHolder);
        if (resolvedStatus != originalStatus) {
          result.setStatus(resolvedStatus);
        }
        try {
          // Test reporting is idempotent due to only working for in progress tests. Once a test is
          // reported it is not considered in progress anymore. DD's test listener will be asked by
          // the framework to report the test again after the retry logic is executed, but it will
          // result in a no-op, avoiding double reporting
          TestListenerHelper.runTestListeners(result, Collections.singletonList(tracingListener));

          // Also set suppress failures beforehand to align execution ordering.
          ddRetryAnalyzer.setSuppressFailures(result);
        } finally {
          if (resolvedStatus != originalStatus) {
            result.setStatus(originalStatus);
          }
        }
      }
    }

    @SuppressWarnings("bytebuddy-exception-suppression")
    @Advice.OnMethodExit
    public static void shouldRetryTestMethod(
        @Advice.Argument(1) final ITestResult result,
        @Advice.Return(readOnly = false) boolean retry) {
      IRetryAnalyzer retryAnalyzer = TestNGUtils.getRetryAnalyzer(result);
      if (retryAnalyzer instanceof RetryAnalyzer) {
        if (!retry && result.isSuccess()) {
          retry = retryAnalyzer.retry(result);
        }
        ((RetryAnalyzer) retryAnalyzer).setWillRetry(retry);
      }
    }
  }

  public static class ModifyStatusAdvice {
    @SuppressWarnings("bytebuddy-exception-suppression")
    @Advice.OnMethodEnter
    public static void modifyStatus(@Advice.Argument(0) final ITestResult result) {
      RetryAnalyzer.modifyStatus(result);
    }
  }

  public static class ModifyStatusTwoArgsAdvice {
    @SuppressWarnings("bytebuddy-exception-suppression")
    @Advice.OnMethodEnter
    public static void modifyStatus(@Advice.Argument(1) final ITestResult result) {
      RetryAnalyzer.modifyStatus(result);
    }
  }
}
