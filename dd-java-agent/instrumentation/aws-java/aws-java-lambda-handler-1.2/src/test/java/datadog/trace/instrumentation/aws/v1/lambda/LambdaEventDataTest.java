package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.json.JsonMapper.toJson;
import static datadog.trace.instrumentation.aws.v1.lambda.LambdaEventData.micros;
import static java.util.Collections.emptyMap;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.test.junit.utils.tabletest.TableTestTypeConverters;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

@TypeConverterSources(TableTestTypeConverters.class)
class LambdaEventDataTest {
  @TableTest({
    "Scenario        | Value                 | Factor | Expected      ",
    "milliseconds    | 1.25                  | 1000   | 1250          ",
    "sub microsecond | 0.0001                | 1000   | 0             ",
    "truncate        | 1.9999                | 1000   | 1999          ",
    "negative        | -1                    | 1000   | 0             ",
    "long max        | 9223372036854775807   | 1      | Long.MAX_VALUE",
    "fraction at max | 9223372036854775807.9 | 1      | Long.MAX_VALUE",
    "overflow        | 9223372036854775808   | 1      | 0             ",
    "scaled max      | 9223372036854775.807  | 1000   | Long.MAX_VALUE",
    "scaled overflow | 9223372036854775.808  | 1000   | 0             "
  })
  void timestampConversionChecksRangeBeforeTruncating(String value, long factor, long expected) {
    assertEquals(expected, micros(value, factor));
    assertEquals(expected, micros(new BigDecimal(value), factor));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"1e100000000", "1e-100000000", "-1e100000000", "1e2147483647", "1e-2147483647"})
  void compactExponentsDoNotExpandDuringEventExtraction(String value) {
    LambdaTrigger trigger =
        new LambdaTriggerExtractor("us-east-1", "fn", emptyMap())
            .extract(
                "{\"detail-type\":\"event\",\"source\":\"custom\",\"detail\":{\"_datadog\":{\"traceparent\":\"parent\",\"x-datadog-start-time\":"
                    + toJson(value)
                    + "}}}");
    assertEquals("aws.eventbridge", trigger.name);
    assertEquals("parent", trigger.carrier.get("traceparent"));
    assertEquals(0, trigger.startMicros);
    assertEquals(0, micros(new BigDecimal(value), 1000));
  }

  @Test
  void unsupportedNumericInputsAreIgnored() {
    assertEquals(0, micros(null, 1000));
    assertEquals(0, micros(Double.NaN, 1000));
    assertEquals(0, micros(Double.POSITIVE_INFINITY, 1000));
    assertEquals(0, micros("not a number", 1000));
  }
}
