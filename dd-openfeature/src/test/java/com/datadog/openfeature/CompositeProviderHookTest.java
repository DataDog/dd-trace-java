package com.datadog.openfeature;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.datadog.openfeature.Provider.Options;
import dev.openfeature.sdk.DefaultHookData;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.FlagValueType;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.HookContext;
import dev.openfeature.sdk.HookData;
import dev.openfeature.sdk.MutableContext;
import dev.openfeature.sdk.Value;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CompositeProviderHookTest {

  private final List<String> calls = new ArrayList<>();

  @Test
  void theProvidersHooksOnlyActAtTheFinallyStage() throws Exception {
    // The composite only calls finallyAfter, so a provider hook acting at another stage would
    // silently never run for it.
    final List<Class<?>> hookClasses = new ArrayList<>();
    for (final Hook<Object> hook :
        new Provider(new Options(), mock(Evaluator.class), Boolean.TRUE).registeredHooks()) {
      hookClasses.add(hook.getClass());
    }
    // Registered only when DD_TRACE_DEBUG and the logger's DEBUG level are both on.
    hookClasses.add(DebugLoggingHook.class);
    assertTrue(hookClasses.contains(ExposureLoggingHook.class), hookClasses::toString);
    for (final Class<?> hookClass : hookClasses) {
      for (final Method stage :
          asList(
              Hook.class.getMethod("before", HookContext.class, Map.class),
              Hook.class.getMethod(
                  "after", HookContext.class, FlagEvaluationDetails.class, Map.class),
              Hook.class.getMethod("error", HookContext.class, Exception.class, Map.class))) {
        assertEquals(
            Hook.class,
            hookClass.getMethod(stage.getName(), stage.getParameterTypes()).getDeclaringClass(),
            () -> hookClass.getSimpleName() + " overrides " + stage.getName());
      }
    }
  }

  @Test
  void registersNothingWithoutHooks() {
    assertTrue(new CompositeProviderHook.Builder().build().isEmpty());
  }

  @Test
  void registersOneHookThatRunsTheHooksInOrder() {
    final List<Hook> registered =
        new CompositeProviderHook.Builder()
            .addIdentifiableTelemetry(new Recording("a"))
            .add(new Recording("b"))
            .addIdentifiableTelemetry(new Recording("c"))
            .build();

    assertEquals(1, registered.size());
    finallyAfter(registered.get(0), hookContext(new MutableContext("user-1")));
    assertEquals(asList("a", "b", "c"), this.calls);
  }

  @Test
  void aHookThatThrowsDoesNotStopTheOthers() {
    final Hook<Object> failing =
        new Hook<Object>() {
          @Override
          public void finallyAfter(
              final HookContext<Object> context,
              final FlagEvaluationDetails<Object> details,
              final Map<String, Object> hints) {
            CompositeProviderHookTest.this.calls.add("failing");
            throw new IllegalStateException("hook failure");
          }
        };
    final Hook composite =
        new CompositeProviderHook.Builder()
            .add(new Recording("a"))
            .add(failing)
            .add(new Recording("b"))
            .build()
            .get(0);

    assertDoesNotThrow(() -> finallyAfter(composite, hookContext(new MutableContext("user-1"))));
    assertEquals(asList("a", "failing", "b"), this.calls);
  }

  @Test
  void skipsAHookForAFlagTypeItDoesNotSupport() {
    final Hook<Object> booleansOnly =
        new Recording("booleans") {
          @Override
          public boolean supportsFlagValueType(final FlagValueType flagValueType) {
            return flagValueType == FlagValueType.BOOLEAN;
          }
        };
    final Hook composite =
        new CompositeProviderHook.Builder()
            .add(booleansOnly)
            .add(new Recording("all"))
            .build()
            .get(0);

    finallyAfter(composite, hookContext(new MutableContext("user-1")));
    assertEquals(asList("all"), this.calls);
  }

  @Test
  void theOptOutSkipsOnlyTelemetryHooks() {
    final Hook composite = optOutComposite();
    final MutableContext context = new MutableContext("user-1");
    context.add(CompositeProviderHook.OPT_OUT_PARAMETER, true);

    finallyAfter(composite, hookContext(context));
    assertEquals(asList("exposure"), this.calls);
  }

  @Test
  void theOptOutIsIgnoredUnlessEnabled() {
    final Hook composite =
        new CompositeProviderHook.Builder()
            .addIdentifiableTelemetry(new Recording("telemetry"))
            .add(new Recording("exposure"))
            .build()
            .get(0);
    final MutableContext context = new MutableContext("user-1");
    context.add(CompositeProviderHook.OPT_OUT_PARAMETER, true);

    finallyAfter(composite, hookContext(context));
    assertEquals(asList("telemetry", "exposure"), this.calls);
  }

  @Test
  @SuppressWarnings("unchecked")
  void keepsTheDecisionTakenBeforeTheContextChanges() {
    final Hook composite = optOutComposite();
    final MutableContext context = new MutableContext("user-1");
    context.add(CompositeProviderHook.OPT_OUT_PARAMETER, true);
    final HookData data = new DefaultHookData();

    composite.before(hookContext(context, data), emptyMap());
    // An application hook removes the parameter after the provider's before hook has run.
    final HookContext<Object> later = hookContext(new MutableContext("user-1"), data);
    finallyAfter(composite, later);
    assertEquals(asList("exposure"), this.calls);
    assertTrue(CompositeProviderHook.optedOutDecision(later));
  }

  @Test
  @SuppressWarnings("unchecked")
  void keepsANotOptedOutDecisionTakenBeforeTheContextChanges() {
    final Hook composite = optOutComposite();
    final HookData data = new DefaultHookData();

    composite.before(hookContext(new MutableContext("user-1"), data), emptyMap());
    // An application hook adds the parameter after the provider's before hook has run.
    final MutableContext changed = new MutableContext("user-1");
    changed.add(CompositeProviderHook.OPT_OUT_PARAMETER, true);
    final HookContext<Object> later = hookContext(changed, data);
    finallyAfter(composite, later);
    assertEquals(asList("telemetry", "exposure"), this.calls);
    assertFalse(CompositeProviderHook.optedOutDecision(later));
  }

  @Test
  @SuppressWarnings("unchecked")
  void decidesAtTheErrorStageWhenTheBeforeStageDidNotRun() {
    final Hook composite = optOutComposite();
    final MutableContext context = new MutableContext("user-1");
    context.add(CompositeProviderHook.OPT_OUT_PARAMETER, true);
    final HookData data = new DefaultHookData();

    composite.error(hookContext(context, data), new RuntimeException("before failed"), emptyMap());
    finallyAfter(composite, hookContext(new MutableContext("user-1"), data));
    assertEquals(asList("exposure"), this.calls);
  }

  /** A failed lookup must skip only telemetry: exposures and debug logging still run. */
  @Test
  @SuppressWarnings("unchecked")
  void aThrowingOptOutLookupSkipsTelemetryButNotTheOtherHooks() {
    final Hook composite = optOutComposite();
    final HookContext<Object> context = hookContext(throwingContext());

    assertDoesNotThrow(() -> composite.before(context, emptyMap()));
    assertDoesNotThrow(() -> finallyAfter(composite, context));
    assertEquals(asList("exposure"), this.calls);
  }

  /** With no telemetry hooks, there's nothing to opt out of, so the parameter is never read. */
  @Test
  @SuppressWarnings("unchecked")
  void withoutTelemetryHooksTheOptOutParameterIsNotRead() {
    final Hook composite =
        new CompositeProviderHook.Builder()
            .add(new Recording("exposure"))
            .optOutEnabled(true)
            .build()
            .get(0);
    final HookContext<Object> context = hookContext(throwingContext());

    assertDoesNotThrow(() -> composite.before(context, emptyMap()));
    finallyAfter(composite, context);
    assertEquals(asList("exposure"), this.calls);
  }

  /** A context whose every lookup throws, as an application-supplied one might. */
  private static EvaluationContext throwingContext() {
    return new MutableContext("user-1") {
      @Override
      public Value getValue(final String key) {
        throw new IllegalStateException("lookup failure");
      }
    };
  }

  @Test
  void exposesTheHooksItRuns() {
    final Recording a = new Recording("a");
    final Recording b = new Recording("b");
    final CompositeProviderHook composite =
        (CompositeProviderHook)
            new CompositeProviderHook.Builder().addIdentifiableTelemetry(a).add(b).build().get(0);

    assertEquals(2, composite.hooks().size());
    assertSame(a, composite.hooks().get(0));
    assertSame(b, composite.hooks().get(1));
    assertEquals("CompositeProviderHook[Recording, Recording]", composite.toString());
  }

  private Hook optOutComposite() {
    return new CompositeProviderHook.Builder()
        .addIdentifiableTelemetry(new Recording("telemetry"))
        .add(new Recording("exposure"))
        .optOutEnabled(true)
        .build()
        .get(0);
  }

  @SuppressWarnings("unchecked")
  private static void finallyAfter(final Hook hook, final HookContext<Object> context) {
    hook.finallyAfter(
        context, FlagEvaluationDetails.<Object>builder().flagKey("flag").build(), emptyMap());
  }

  private static HookContext<Object> hookContext(final EvaluationContext context) {
    return hookContext(context, new DefaultHookData());
  }

  private static HookContext<Object> hookContext(
      final EvaluationContext context, final HookData data) {
    return HookContext.<Object>builder()
        .flagKey("flag")
        .type(FlagValueType.STRING)
        .defaultValue("default")
        .ctx(context)
        .hookData(data)
        .build();
  }

  private class Recording implements Hook<Object> {
    private final String name;

    Recording(final String name) {
      this.name = name;
    }

    @Override
    public void finallyAfter(
        final HookContext<Object> context,
        final FlagEvaluationDetails<Object> details,
        final Map<String, Object> hints) {
      CompositeProviderHookTest.this.calls.add(this.name);
    }
  }
}
