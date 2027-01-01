package datadog.trace.instrumentation.jdbc;

import datadog.trace.test.junit.utils.config.WithConfig;

/**
 * Enabling the jdbc integration explicitly, for example to trace only some integrations, must not
 * turn the capture on: the values must never be reported without enabling the capture itself.
 */
@WithConfig(key = "integration.jdbc.enabled", value = "true")
class QueryParametersCaptureJdbcEnabledForkedTest extends QueryParametersCaptureDisabledTest {
}
