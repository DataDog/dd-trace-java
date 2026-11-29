package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.Constants.CI_VISIBILITY_INSTRUMENTATION_NAME;

import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import datadog.trace.civisibility.domain.TestContextImpl;
import java.util.List;

/**
 * Spans that carry coverage records to the coverage payload, for records that no test span carries:
 * the parts of Shared, and the reports of tests that waited for an enumeration to end. Only that
 * payload writes such spans.
 */
final class CoverageCarriers {

  /** The most records that one carrier trace holds. */
  static final int RECORDS_PER_TRACE = 64;

  private CoverageCarriers() {}

  /**
   * Writes the records, one per carrier span, in traces of at most {@link #RECORDS_PER_TRACE}
   * spans.
   *
   * @param records the stores whose reports the spans carry; the payload asks each for its report
   *     when it writes the span
   */
  static void write(
      AgentTracer.TracerAPI tracer, String operationName, List<? extends CoverageStore> records) {
    for (int start = 0; start < records.size(); start += RECORDS_PER_TRACE) {
      List<? extends CoverageStore> traceRecords =
          records.subList(start, Math.min(records.size(), start + RECORDS_PER_TRACE));
      AgentSpan root = null;
      for (CoverageStore record : traceRecords) {
        AgentSpan span =
            tracer
                .buildSpan(CI_VISIBILITY_INSTRUMENTATION_NAME, operationName)
                .ignoreActiveSpan()
                .asChildOf(
                    root != null
                        ? root.spanContext()
                        : new TagContext(CIConstants.CIAPP_TEST_ORIGIN, null))
                .withRequestContextData(
                    RequestContextSlot.CI_VISIBILITY, new TestContextImpl(record))
                .start();
        span.setSpanType(InternalSpanTypes.TEST_SHARED_COVERAGE);
        if (root == null) {
          root = span;
        } else {
          span.finish();
        }
      }
      if (root != null) {
        // the trace is written once its root finished
        root.finish();
      }
    }
  }
}
