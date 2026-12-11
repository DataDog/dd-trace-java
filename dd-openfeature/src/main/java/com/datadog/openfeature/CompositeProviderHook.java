package com.datadog.openfeature;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Collections.unmodifiableList;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.Hook;
import dev.openfeature.sdk.HookContext;
import dev.openfeature.sdk.Value;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The provider's hooks, registered with OpenFeature as one hook.
 *
 * <p>On every evaluation, the OpenFeature SDK builds a list entry, a hook context and hook data for
 * each registered hook, then calls each hook at every stage. All of the provider's hooks only act
 * at the final stage, so running them behind one hook pays that setup once, whatever the number of
 * hooks.
 *
 * <p>It keeps what the SDK does for separate hooks: the hooks run in registration order, a hook is
 * skipped for a flag type it does not support, and a hook that throws is logged without stopping
 * the others. The hooks share this hook's {@link HookContext}, including its hook data, so any hook
 * data keys they use must be distinct.
 *
 * <p>It also gates the identifiable evaluation telemetry hooks on the {@code
 * dd_evaluation_telemetry_opt_out} context parameter, deciding once per evaluation for all of them.
 * If reading that parameter throws while the decision is captured, those hooks are skipped and the
 * others still run, as they did when each identifiable telemetry hook was gated separately.
 */
final class CompositeProviderHook implements Hook<Object> {
  private static final Logger log = LoggerFactory.getLogger(CompositeProviderHook.class);
  static final String OPT_OUT_PARAMETER = "dd_evaluation_telemetry_opt_out";
  private static final String OPT_OUT_DECISION = "datadog.evaluationTelemetryOptOut";
  private final Hook<Object>[] hooks;
  /**
   * Parallel to {@link #hooks}: whether the identifiable telemetry opt-out skips the hook.
   */
  private final boolean[] identifiableTelemetry;
  private final boolean optOutEnabled;
  private final AtomicBoolean warnedOptOutLookup = new AtomicBoolean();

  private CompositeProviderHook(
      final Hook<Object>[] hooks,
      final boolean[] identifiableTelemetry,
      final boolean optOutEnabled
  ) {
    this.hooks = hooks;
    this.identifiableTelemetry = identifiableTelemetry;
    this.optOutEnabled = optOutEnabled;
  }

  /**
   * Collects the provider's hooks in the order they run.
   *
   * <p>Only the hooks' {@link Hook#finallyAfter} runs: a hook added here that acts at the before,
   * after or error stage would never be called for those stages, so register such a hook with the
   * SDK on its own instead.
   */
  static final class Builder {
    private final List<Hook<?>> hooks = new ArrayList<>(5);
    private final List<Boolean> identifiableTelemetry = new ArrayList<>(5);
    private boolean optOutEnabled;

    /**
     * Adds an identifiable evaluation telemetry hook, which the opt-out skips when enabled.
     */
    Builder addIdentifiableTelemetry(final Hook<?> hook) {
      return add(hook, true);
    }

    /**
     * Adds a hook that always runs, such as exposures or local debug diagnostics.
     */
    Builder add(final Hook<?> hook) {
      return add(hook, false);
    }

    /**
     * Honors the {@code dd_evaluation_telemetry_opt_out} parameter for telemetry hooks.
     */
    Builder optOutEnabled(final boolean optOutEnabled) {
      this.optOutEnabled = optOutEnabled;
      return this;
    }

    private Builder add(final Hook<?> hook, final boolean isIdentifiableTelemetry) {
      this.hooks.add(hook);
      this.identifiableTelemetry.add(isIdentifiableTelemetry);
      return this;
    }

    /**
     * Returns the hooks to register: none, or the one composite hook.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    List<Hook> build() {
      if (this.hooks.isEmpty()) {
        return emptyList();
      }
      final boolean[] identifiableTelemetry = new boolean[this.identifiableTelemetry.size()];
      boolean anyIdentifiableTelemetry = false;
      for (int i = 0; i < identifiableTelemetry.length; i++) {
        identifiableTelemetry[i] = this.identifiableTelemetry.get(i);
        anyIdentifiableTelemetry |= identifiableTelemetry[i];
      }
      // Without telemetry hooks, the opt-out has nothing to skip: don't read its parameter.
      return singletonList(
          new CompositeProviderHook(
              this.hooks.toArray(new Hook[0]),
              identifiableTelemetry,
              this.optOutEnabled && anyIdentifiableTelemetry
          )
      );
    }
  }

  /**
   * The hooks behind this one, in the order they run.
   */
  List<Hook<Object>> hooks() {
    return unmodifiableList(asList(this.hooks));
  }

  @Override
  public Optional<EvaluationContext> before(
      final HookContext<Object> context,
      final Map<String, Object> hints
  ) {
    if (this.optOutEnabled) {
      // Provider before hooks see the merged context, including application before hooks.
      // Hook data belongs to this evaluation, including nested and concurrent calls.
      captureOptOutDecision(context);
    }
    return Optional.empty();
  }

  @Override
  public void error(
      final HookContext<Object> context,
      final Exception error,
      final Map<String, Object> hints
  ) {
    // A failing application before hook can prevent our before hook from running. Preserve its
    // decision before application error hooks can change the context.
    if (this.optOutEnabled && context.getHookData().get(OPT_OUT_DECISION) == null) {
      captureOptOutDecision(context);
    }
  }

  @Override
  public void finallyAfter(
      final HookContext<Object> context,
      final FlagEvaluationDetails<Object> details,
      final Map<String, Object> hints
  ) {
    // In normal evaluations before (or error when before was skipped) has already captured this.
    // Capture here only for SDK paths that invoke finally without either earlier stage.
    if (this.optOutEnabled && context.getHookData().get(OPT_OUT_DECISION) == null) {
      captureOptOutDecision(context);
    }
    final boolean optedOut = this.optOutEnabled && optedOutDecision(context);
    final Hook<Object>[] hooks = this.hooks;
    for (int i = 0; i < hooks.length; i++) {
      final Hook<Object> hook = hooks[i];
      if ((optedOut && this.identifiableTelemetry[i])
          || !hook.supportsFlagValueType(context.getType())) {
        continue;
      }
      try {
        hook.finallyAfter(context, details, hints);
      } catch (final Exception e) {
        // As the SDK does for a failing finally hook: log it and run the rest.
        log.error("Unhandled exception when running finallyAfter hook {}", hook.getClass(), e);
      }
    }
  }

  /**
   * Whether the composite's final effective decision opted this evaluation out.
   */
  static boolean optedOutDecision(final HookContext<?> context) {
    return context != null && Boolean.TRUE.equals(context.getHookData().get(OPT_OUT_DECISION));
  }

  /**
   * Captures the decision once; a failed lookup opts out without failing flag evaluation.
   */
  private void captureOptOutDecision(final HookContext<Object> context) {
    boolean optedOut = true;
    try {
      optedOut = isOptedOut(context.getCtx());
    } catch (final Exception e) {
      // A context that throws can do so on every evaluation, so warn once, then log at debug.
      if (this.warnedOptOutLookup.compareAndSet(false, true)) {
        log.warn(
            "Could not read the {} context parameter; skipping identifiable evaluation telemetry for this"
            + " evaluation. Later failures are logged at debug level",
            OPT_OUT_PARAMETER,
            e
        );
      } else {
        log.debug("Could not read the {} context parameter", OPT_OUT_PARAMETER, e);
      }
    }
    context.getHookData().set(OPT_OUT_DECISION, optedOut);
  }

  private static boolean isOptedOut(final EvaluationContext context) {
    final Value value = context == null ? null : context.getValue(OPT_OUT_PARAMETER);
    return value != null && value.isBoolean() && Boolean.TRUE.equals(value.asBoolean());
  }

  @Override
  public String toString() {
    final StringBuilder names = new StringBuilder("CompositeProviderHook[");
    for (int i = 0; i < this.hooks.length; i++) {
      names.append(i == 0 ? "" : ", ").append(this.hooks[i].getClass().getSimpleName());
    }
    return names.append(']').toString();
  }
}
