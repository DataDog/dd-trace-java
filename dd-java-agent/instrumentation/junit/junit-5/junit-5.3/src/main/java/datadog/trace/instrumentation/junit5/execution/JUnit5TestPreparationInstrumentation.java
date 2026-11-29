package datadog.trace.instrumentation.junit5.execution;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.muzzle.Reference;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.coverage.CoverageWindow;
import datadog.trace.api.civisibility.coverage.SuiteSetupWindow;
import datadog.trace.api.civisibility.coverage.TestPreparationWindow;
import java.util.Optional;
import net.bytebuddy.asm.Advice;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;

/**
 * Opens the coverage windows of the work that JUnit Platform engines built on its hierarchical
 * engine (Jupiter, Spock 2) do outside a test's own run: a test's preparation, where Jupiter builds
 * the test instance before it reports the test started, and a suite's setup, where a class runs its
 * {@code @BeforeAll} methods and a test template computes its first arguments, up to the hand-over
 * to its first child. A test template's later arguments are setup too when its rows are credited
 * with its whole enumeration (see {@link SuiteSetupWindow#ENUMERATION_PROPERTY}). A test template
 * invocation's preparation also takes the construction of its descriptor, where Jupiter computes
 * the invocation's display name from its arguments.
 */
@AutoService(InstrumenterModule.class)
public class JUnit5TestPreparationInstrumentation extends InstrumenterModule.CiVisibility
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  private static final String TEST_TEMPLATE_INVOCATION =
      "org.junit.jupiter.engine.descriptor.TestTemplateInvocationTestDescriptor";

  public JUnit5TestPreparationInstrumentation() {
    super("ci-visibility", "junit-5");
  }

  @Override
  public boolean isEnabled() {
    return super.isEnabled() && Config.get().isCiVisibilityCoverageLineProbesEnabled();
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "org.junit.platform.engine.support.hierarchical.NodeTestTask",
      // absent from JUnit Platform 1.3, which waits for dynamic children in NodeTestTask itself
      "org.junit.platform.engine.support.hierarchical.NodeTestTask$DefaultDynamicTestExecutor",
      TEST_TEMPLATE_INVOCATION
    };
  }

  @Override
  public Reference[] additionalMuzzleReferences() {
    return new Reference[] {
      new Reference.Builder("org.junit.platform.engine.support.hierarchical.NodeTestTask")
          .withField(
              new String[0], 0, "testDescriptor", "Lorg/junit/platform/engine/TestDescriptor;")
          .withMethod(new String[0], 0, "prepare", "V")
          .withMethod(new String[0], 0, "executeRecursively", "V")
          .withMethod(
              new String[0],
              0,
              "setParentContext",
              "V",
              "Lorg/junit/platform/engine/support/hierarchical/EngineExecutionContext;")
          .build()
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("prepare").and(takesNoArguments()),
        JUnit5TestPreparationInstrumentation.class.getName() + "$PrepareAdvice");
    transformer.applyAdvice(
        named("executeRecursively").and(takesNoArguments()),
        JUnit5TestPreparationInstrumentation.class.getName() + "$ExecuteAdvice");
    transformer.applyAdvice(
        named("setParentContext").and(takesArguments(1)),
        JUnit5TestPreparationInstrumentation.class.getName() + "$HandOverAdvice");
    transformer.applyAdvice(
        named("awaitFinished").and(takesNoArguments()),
        JUnit5TestPreparationInstrumentation.class.getName() + "$AwaitAdvice");
    transformer.applyAdvice(
        isConstructor().and(isDeclaredBy(named(TEST_TEMPLATE_INVOCATION))),
        JUnit5TestPreparationInstrumentation.class.getName() + "$ConstructionAdvice");
  }

  public static class PrepareAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void openPreparationWindow(
        @Advice.FieldValue("testDescriptor") TestDescriptor testDescriptor) {
      if (testDescriptor.isTest()) {
        Optional<TestDescriptor> parent = testDescriptor.getParent();
        TestPreparationWindow.open(testDescriptor, parent.isPresent() ? parent.get() : null);
      }
    }
  }

  /**
   * Jupiter constructs the descriptor of a test template invocation, computing its display name
   * from the invocation's arguments, on the template's thread. A constructor that throws leaves its
   * window open until the template finishes.
   */
  public static class ConstructionAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static CoverageWindow openConstructionWindow() {
      return TestPreparationWindow.openConstruction();
    }

    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void closeConstructionWindow(
        @Advice.This Object testDescriptor, @Advice.Enter CoverageWindow window) {
      TestPreparationWindow.closeConstruction(window, testDescriptor);
    }
  }

  /** A node runs: a container's setup starts, and ends at the latest when the container ends. */
  public static class ExecuteAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void openSuiteSetupWindow(
        @Advice.FieldValue("testDescriptor") TestDescriptor testDescriptor) {
      if (testDescriptor.isTest()) {
        return;
      }
      Optional<TestDescriptor> parent = testDescriptor.getParent();
      Optional<TestSource> source = testDescriptor.getSource();
      // classes and test templates run setup for their tests; engines and other containers do not
      boolean yieldsTests = source.isPresent() && source.get() instanceof MethodSource;
      boolean hasSetup = yieldsTests || (source.isPresent() && source.get() instanceof ClassSource);
      SuiteSetupWindow.open(
          testDescriptor, parent.isPresent() ? parent.get() : null, hasSetup, yieldsTests);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void finishSuite(
        @Advice.FieldValue("testDescriptor") TestDescriptor testDescriptor) {
      if (!testDescriptor.isTest()) {
        TestPreparationWindow.discardOpenConstruction();
        SuiteSetupWindow.finish(testDescriptor);
      }
    }
  }

  /**
   * A container hands its context to a child before the child is prepared, on the container's
   * thread, after its own setup: static children once {@code before} and {@code execute} returned,
   * dynamic children (test template invocations, dynamic tests) from within {@code execute}.
   */
  public static class HandOverAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void handOver(
        @Advice.FieldValue("testDescriptor") TestDescriptor testDescriptor) {
      Optional<TestDescriptor> parent = testDescriptor.getParent();
      if (parent.isPresent()) {
        SuiteSetupWindow.handOver(parent.get());
      }
    }
  }

  /** A node yielded its dynamic children and waits for them, on the node's thread. */
  public static class AwaitAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void endEnumeration() {
      SuiteSetupWindow.endEnumeration();
    }
  }
}
