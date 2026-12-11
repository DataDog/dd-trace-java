package datadog.trace.instrumentation.junit4.execution;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.instrumentation.junit4.JUnit4Instrumentation.JUNIT4_INST_PACKAGE;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.instrumentation.junit4.JUnit4Utils;
import datadog.trace.instrumentation.junit4.MUnitUtils;
import datadog.trace.instrumentation.junit4.TestEventsHandlerHolder;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import munit.MUnitRunner;
import net.bytebuddy.asm.Advice;
import org.junit.runner.Description;
import org.junit.runner.notification.RunNotifier;
import scala.concurrent.Future;

@AutoService(InstrumenterModule.class)
public class MUnitExecutionInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public MUnitExecutionInstrumentation() {
    super("ci-visibility", "junit-4", "junit-4-munit", "test-retry");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled()
        && Config.get().getCiVisibilityExecutionConfig().executionPoliciesEnabled();
  }

  @Override
  public String instrumentedType() {
    return "munit.MUnitRunner";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      JUNIT4_INST_PACKAGE + ".MUnitUtils",
      JUNIT4_INST_PACKAGE + ".SkippedByDatadog",
      JUNIT4_INST_PACKAGE + ".JUnit4Utils",
      JUNIT4_INST_PACKAGE + ".TracingListener",
      JUNIT4_INST_PACKAGE + ".TestEventsHandlerHolder",
      packageName + ".FailureSuppressingNotifier"
    };
  }

  @Override
  public Map<String, String> contextStore() {
    return Collections.singletonMap(
        "org.junit.runner.Description", TestExecutionTracker.class.getName());
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("runTest").and(takesArgument(0, named("org.junit.runner.notification.RunNotifier"))),
        MUnitExecutionInstrumentation.class.getName() + "$ExecutionAdvice");
  }

  public static class ExecutionAdvice {
    @SuppressWarnings("bytebuddy-exception-suppression")
    @Advice.OnMethodEnter(skipOn = Future.class)
    public static Future<?> apply(
        @Advice.Origin Method runTest,
        @Advice.This MUnitRunner runner,
        @Advice.Argument(0) RunNotifier notifier,
        @Advice.Argument(1) Object test) {
      if (notifier instanceof FailureSuppressingNotifier) {
        // notifier already wrapped, run original method
        return null;
      }

      Description description = MUnitUtils.createDescription(runner, test);
      TestIdentifier testIdentifier = JUnit4Utils.toTestIdentifier(description);
      TestSourceData testSourceData = JUnit4Utils.toTestSourceData(description);
      Collection<String> testTags = MUnitUtils.getCategories(description);

      TestExecutionPolicy executionPolicy =
          TestEventsHandlerHolder.HANDLERS
              .get(TestFrameworkInstrumentation.MUNIT)
              .executionPolicy(testIdentifier, testSourceData, testTags);
      if (!executionPolicy.applicable()) {
        // retries not applicable, run original method
        return null;
      }

      InstrumentationContext.get(Description.class, TestExecutionTracker.class)
          .put(description, executionPolicy);

      Future<?> result = Future.successful(false);

      FailureSuppressingNotifier failureSuppressingNotifier =
          new FailureSuppressingNotifier(executionPolicy, notifier);
      do {
        try {
          runTest.setAccessible(true);
          result = (Future<?>) runTest.invoke(runner, failureSuppressingNotifier, test);
        } catch (Throwable ignored) {
        }
      } while (executionPolicy.applicable());

      // skip original method
      return result;
    }

    @SuppressWarnings("bytebuddy-exception-suppression")
    @Advice.OnMethodExit
    public static void returnResult(
        @Advice.Enter Future<?> overriddenResult,
        @Advice.Return(readOnly = false) Future<?> result) {
      if (overriddenResult != null) {
        result = overriddenResult;
      }
    }
  }
}
