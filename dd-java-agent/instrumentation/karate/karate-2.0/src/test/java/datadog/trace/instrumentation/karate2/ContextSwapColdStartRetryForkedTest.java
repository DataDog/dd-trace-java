package datadog.trace.instrumentation.karate2;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import datadog.trace.api.DisableTestTrace;
import datadog.trace.test.junit.utils.config.WithConfig;

@DisableTestTrace(
    reason = "exercise the first Karate scenario without tracing the outer JUnit test"
)
@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class ContextSwapColdStartRetryForkedTest extends LegacyColdStartRetryForkedTest {
}
