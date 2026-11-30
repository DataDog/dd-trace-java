package datadog.trace.instrumentation.maven.surefire.junit4;

import static datadog.trace.agent.tooling.bytebuddy.matcher.ClassLoaderMatchers.hasClassNamed;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.instrumentation.junit4.JUnit4Instrumentation;
import datadog.trace.instrumentation.junit4.JUnit4Utils;
import datadog.trace.instrumentation.junit4.TestEventsHandlerHolder;
import datadog.trace.instrumentation.junit4.order.JUnit4FailFastClassOrderer;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.maven.surefire.api.util.TestsToRun;

@AutoService(InstrumenterModule.class)
public class JUnit4ClassOrderInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {
  public JUnit4ClassOrderInstrumentation() {
    super("ci-visibility", "maven", "surefire", "junit4");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && Config.get().getCiVisibilityTestOrder() != null;
  }

  @Override
  public ElementMatcher.Junction<ClassLoader> classLoaderMatcher() {
    return hasClassNamed("org.junit.Test");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.maven.surefire.api.util.DefaultRunOrderCalculator";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      JUnit4Instrumentation.class.getPackage().getName() + ".JUnit4Utils",
      JUnit4Instrumentation.class.getPackage().getName() + ".TestEventsHandlerHolder",
      JUnit4Instrumentation.class.getPackage().getName() + ".SkippedByDatadog",
      JUnit4Instrumentation.class.getPackage().getName() + ".TracingListener",
      JUnit4Instrumentation.class.getPackage().getName() + ".order.JUnit4FailFastClassOrderer",
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String testsToRunType = "org.apache.maven.surefire.api.util.TestsToRun";
    transformer.applyAdvice(
        named("orderTestClasses")
            .and(takesArguments(1))
            .and(takesArgument(0, named(testsToRunType)))
            .and(returns(named(testsToRunType))),
        JUnit4ClassOrderInstrumentation.class.getName() + "$OrderTestClassesAdvice");
  }

  public static class OrderTestClassesAdvice {
    @SuppressWarnings("bytebuddy-exception-suppression")
    @SuppressFBWarnings(
        value = "UC_USELESS_OBJECT",
        justification = "testsToRun is the return value modified by the advice")
    @Advice.OnMethodExit
    public static void onOrderTestClasses(@Advice.Return(readOnly = false) TestsToRun testsToRun) {
      if (testsToRun == null) {
        return;
      }

      String testOrder = Config.get().getCiVisibilityTestOrder();
      if (!CIConstants.FAIL_FAST_TEST_ORDER.equalsIgnoreCase(testOrder)) {
        throw new IllegalArgumentException("Unknown test order: " + testOrder);
      }

      List<Class<?>> testClasses = new ArrayList<>();
      boolean hasJUnit4Tests = false;

      for (Class<?> testClass : testsToRun) {
        testClasses.add(testClass);
        if (!hasJUnit4Tests
            && !JUnit4FailFastClassOrderer.getOrderableTestMethods(testClass).isEmpty()) {
          hasJUnit4Tests = true;
        }
      }

      if (!hasJUnit4Tests) {
        return;
      }

      TestEventsHandlerHolder.start(
          TestFrameworkInstrumentation.JUNIT4, JUnit4Utils.capabilities(true));

      testClasses.sort(
          new JUnit4FailFastClassOrderer(
              TestEventsHandlerHolder.HANDLERS.get(TestFrameworkInstrumentation.JUNIT4)));

      testsToRun = new TestsToRun(new LinkedHashSet<>(testClasses));
    }
  }
}
