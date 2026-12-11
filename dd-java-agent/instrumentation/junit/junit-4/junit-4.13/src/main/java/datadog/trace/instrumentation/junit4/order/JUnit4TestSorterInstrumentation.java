package datadog.trace.instrumentation.junit4.order;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.extendsClass;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.instrumentation.junit4.JUnit4Instrumentation.JUNIT4_INST_PACKAGE;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.events.TestDescriptor;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.telemetry.tag.TestFrameworkInstrumentation;
import datadog.trace.instrumentation.junit4.TestEventsHandlerHolder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.runner.manipulation.Sorter;

@AutoService(InstrumenterModule.class)
public class JUnit4TestSorterInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {
  public JUnit4TestSorterInstrumentation() {
    super("ci-visibility", "junit-4", "test-order");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && Config.get().getCiVisibilityExecutionConfig().testOrder() != null;
  }

  @Override
  public String hierarchyMarkerType() {
    return "org.junit.runner.Runner";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return extendsClass(named(hierarchyMarkerType()))
        .and(implementsInterface(named("org.junit.runner.manipulation.Sortable")));
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
      JUNIT4_INST_PACKAGE + ".SkippedByDatadog",
      JUNIT4_INST_PACKAGE + ".TracingListener",
      JUNIT4_INST_PACKAGE + ".JUnit4Utils",
      JUNIT4_INST_PACKAGE + ".TestEventsHandlerHolder",
      packageName + ".FailFastDescriptionComparator",
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("sort").and(takesArgument(0, named("org.junit.runner.manipulation.Sorter"))),
        JUnit4TestSorterInstrumentation.class.getName() + "$SorterAdvice");
  }

  public static class SorterAdvice {
    @Advice.OnMethodEnter
    public static void onOrdering(@Advice.Argument(value = 0, readOnly = false) Sorter sorter) {
      String testOrder = Config.get().getCiVisibilityExecutionConfig().testOrder();
      TestEventsHandler<TestSuiteDescriptor, TestDescriptor> handler =
          TestEventsHandlerHolder.HANDLERS.get(TestFrameworkInstrumentation.JUNIT4);
      if (CIConstants.FAIL_FAST_TEST_ORDER.equalsIgnoreCase(testOrder) && handler != null) {
        // use sorter provided when elements are equal (same execution priority)
        sorter = new Sorter(new FailFastDescriptionComparator(handler).thenComparing(sorter));
      } else {
        throw new IllegalArgumentException("Unknown test order: " + testOrder);
      }
    }
  }
}
