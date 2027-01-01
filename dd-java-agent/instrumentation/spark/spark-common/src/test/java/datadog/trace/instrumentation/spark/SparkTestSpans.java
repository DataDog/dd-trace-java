package datadog.trace.instrumentation.spark;

import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.DDSpan;
import java.util.List;

/** Lookups over the spans that Spark listener tests report. */
final class SparkTestSpans {
  private SparkTestSpans() {}

  static List<DDSpan> allReportedSpans(ListWriter writer) {
    return writer.stream().flatMap(List::stream).collect(toList());
  }

  static List<DDSpan> spans(List<DDSpan> all, String operationName) {
    return all.stream()
        .filter(span -> operationName.contentEquals(span.getOperationName()))
        .collect(toList());
  }

  static DDSpan onlySpan(List<DDSpan> all, String operationName) {
    List<DDSpan> matching = spans(all, operationName);
    assertEquals(1, matching.size(), "expected exactly one " + operationName);
    return matching.get(0);
  }

  static long metric(DDSpan span, String name) {
    Object value = span.getTag(name);
    assertInstanceOf(Number.class, value, name + " should be a metric");
    return ((Number) value).longValue();
  }
}
