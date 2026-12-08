package datadog.trace.instrumentation.mongo;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;

import datadog.trace.test.junit.utils.config.WithConfig;

@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class ContextSwapMongoPendingSpanTest extends MongoPendingSpanTest {}
