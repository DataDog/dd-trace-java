package datadog.trace.agent.tooling;

import static datadog.trace.agent.tooling.CombiningTransformerBuilder.isEnabled;
import static datadog.trace.api.instrumentation.InstrumentationConfig.INSTRUMENTATION_CONFIG_DESC;
import static net.bytebuddy.matcher.ElementMatchers.none;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.config.test.TestConfigs;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import datadog.trace.agent.tooling.bytebuddy.matcher.DDElementMatchers;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import datadog.trace.api.instrumentation.InstrumentationConfig;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class CombiningTransformerBuilderEnablementTest {
  static {
    TypePoolFacade.registerAsSupplier();
    DDElementMatchers.registerAsSupplier();
  }

  @TableTest({
    "scenario                    | defaultEnabled | toggle | enabled",
    "enabled by default          | true           |        | true   ",
    "disabled by default         | false          |        | false  ",
    "disabled by its toggle      | true           | false  | false  ",
    "enabled by its toggle       | false          | true   | true   ",
    "invalid toggle uses default | false          | asdf   | false  "
  })
  void decidesFromTheTogglesThenTheDefault(
      boolean defaultEnabled, @Nullable String toggle, boolean enabled) {
    TestModule module = new TestModule(defaultEnabled, true);

    assertEquals(enabled, isEnabled(instrumentation(toggle), module));
  }

  @TableTest({
    "scenario           | toggle | enabled",
    "by default         |        | false  ",
    "enabled by toggle  | true   | false  ",
    "disabled by toggle | false  | false  "
  })
  void requiresTheConditionsOfTheModule(@Nullable String toggle, boolean enabled) {
    TestModule module = new TestModule(true, false);

    assertEquals(enabled, isEnabled(instrumentation(toggle), module));
  }

  @Test
  void skipsTheConditionsOfTheModuleWhenItsToggleDisablesIt() {
    TestModule module = new TestModule(true, true);

    assertFalse(isEnabled(instrumentation("false"), module));
    assertEquals(0, module.conditionChecks.get());
  }

  @Test
  void disablesAsyncPropagationSuppressionWithTheJavaConcurrentToggle() {
    TestSuppression suppression = new TestSuppression();

    assertTrue(isEnabled(instrumentation("DD_TRACE_JAVA_CONCURRENT_ENABLED", null), suppression));
    assertFalse(
        isEnabled(instrumentation("DD_TRACE_JAVA_CONCURRENT_ENABLED", "false"), suppression));
  }

  private static InstrumentationConfig instrumentation(@Nullable String toggle) {
    return instrumentation("DD_TRACE_TEST_ENABLED", toggle);
  }

  private static InstrumentationConfig instrumentation(String key, @Nullable String toggle) {
    return TestConfigs.builder()
        .set(key, toggle)
        .buildTime()
        .build()
        .load(INSTRUMENTATION_CONFIG_DESC);
  }

  static class TestModule extends InstrumenterModule.Tracing {
    private final boolean defaultEnabled;
    private final boolean conditionsMet;
    final AtomicInteger conditionChecks = new AtomicInteger();

    TestModule(boolean defaultEnabled, boolean conditionsMet) {
      super("test");
      this.defaultEnabled = defaultEnabled;
      this.conditionsMet = conditionsMet;
    }

    @Override
    protected boolean defaultEnabled() {
      return this.defaultEnabled;
    }

    @Override
    public boolean isEnabled() {
      this.conditionChecks.incrementAndGet();
      return this.conditionsMet;
    }
  }

  static class TestSuppression extends AsyncPropagationSuppressingInstrumentation
      implements Instrumenter.ForSingleType {
    @Override
    public String instrumentedType() {
      return "test.Suppressed";
    }

    @Override
    protected ElementMatcher<? super MethodDescription> suppressedMethods() {
      return none();
    }
  }
}
