package datadog.trace.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class SdkModeTest {

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"datadog", "DATADOG", "", " "})
  void datadogValues(String value) {
    assertEquals(SdkMode.DATADOG, SdkMode.parse(value));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"otel", "OTEL", " otel ", "opentelemetry", "OpenTelemetry", " opentelemetry "})
  void otelValues(String value) {
    assertEquals(SdkMode.OTEL, SdkMode.parse(value));
  }

  @ParameterizedTest
  @ValueSource(strings = {"invalid", "not-an-sdk-mode", "otel2", "open telemetry"})
  void invalidValues(String value) {
    assertNull(SdkMode.parse(value));
  }

  @ParameterizedTest
  @ValueSource(strings = {"datadog", "otel"})
  void configValueRoundTrips(String value) {
    assertEquals(value, SdkMode.parse(value).configValue());
  }
}
