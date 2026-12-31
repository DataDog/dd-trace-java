package com.datadog.iast.telemetry;

import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static datadog.trace.api.iast.telemetry.IastMetric.EXECUTED_TAINTED;
import static datadog.trace.api.iast.telemetry.IastMetric.REQUEST_TAINTED;
import static datadog.trace.api.iast.telemetry.IastMetric.TRACE_METRIC_PREFIX;
import static datadog.trace.api.iast.telemetry.IastMetric.Tag.SOURCE_TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.RequestEndedHandler;
import com.datadog.iast.model.Source;
import com.datadog.iast.taint.Ranges;
import com.datadog.iast.telemetry.taint.TaintedObjectsWithTelemetry;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.api.iast.VulnerabilityTypes;
import datadog.trace.api.iast.telemetry.IastMetric;
import datadog.trace.api.iast.telemetry.IastMetricCollector;
import datadog.trace.api.iast.telemetry.IastMetricCollector.IastMetricData;
import datadog.trace.api.iast.telemetry.Verbosity;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class TelemetryRequestEndedHandlerTest extends IastModuleImplJavaTestBase {
  private static IastMetricCollector defaultCollector;
  protected RequestEndedHandler delegate;
  protected IastMetricCollector globalCollector;

  @BeforeAll
  static void saveDefaultCollector() {
    defaultCollector = IastMetricCollector.get();
  }

  @AfterAll
  static void restoreDefaultCollector() {
    IastMetricCollector.register(defaultCollector);
  }

  @BeforeEach
  void setup() {
    clearIastModules();
    delegate = spy(new RequestEndedHandler(dependencies));
    globalCollector = new IastMetricCollector();
    IastMetricCollector.register(globalCollector);
    ctx.setTaintedObjects(TaintedObjectsWithTelemetry.build(Verbosity.DEBUG, ctx));
    ctx.setCollector(new IastMetricCollector());
  }

  @Test
  void requestEndsPropagatesTaintedMapMetrics() {
    // given
    TelemetryRequestEndedHandler handler = new TelemetryRequestEndedHandler(delegate);
    String toTaint = "hello";
    Source source = new Source(SourceTypes.REQUEST_PARAMETER_VALUE, "name", "value");
    ctx.getTaintedObjects().taint(toTaint, Ranges.forCharSequence(toTaint, source));
    // when
    handler.apply(reqCtx, span);
    // then
    verify(delegate).apply(reqCtx, span);
    verify(traceSegment).setTagTop("_dd.iast.telemetry.request.tainted", 1L);
    // when
    globalCollector.prepareMetrics();
    Collection<IastMetricData> drained = globalCollector.drain();
    // then
    assertNotNull(findMetric(drained, REQUEST_TAINTED));
    assertNotNull(findMetric(drained, EXECUTED_TAINTED));
  }

  @Test
  void telemetryWithRequestScopedMetric() {
    // given
    TelemetryRequestEndedHandler handler = new TelemetryRequestEndedHandler(delegate);
    IastMetric metric = REQUEST_TAINTED;
    // when
    ctx.getMetricCollector().addMetric(metric, (byte) -1, 1);
    handler.apply(reqCtx, span);
    // then
    verify(delegate).apply(reqCtx, span);
    verify(traceSegment).setTagTop(TRACE_METRIC_PREFIX + getSpanTagValue(metric, (byte) -1), 1L);
    // when
    globalCollector.prepareMetrics();
    List<IastMetricData> drained = new ArrayList<>(globalCollector.drain());
    // then
    assertEquals(1, drained.size());
    IastMetricData data = drained.get(0);
    assertEquals(REQUEST_TAINTED, data.getMetric());
    assertEquals("count", data.type);
    assertEquals(1L, data.value.longValue());
  }

  @TableTest({
      "scenario                                      | metrics                           "
      + "                                                                                  "
      + "                                                                       ",
      "List of only request scoped metrics           | [REQUEST_TAINTED(123), 'EXECUTED_"
      + "SOURCE(REQUEST_PARAMETER_VALUE, 2)', 'EXECUTED_SOURCE(REQUEST_HEADER_VALUE, 4)', "
      + "'EXECUTED_SINK(SQL_INJECTION, 1)', 'EXECUTED_SINK(COMMAND_INJECTION, 2)']",
      "Mix between global and request scoped metrics | [REQUEST_TAINTED(123), "
      + "'INSTRUMENTED_SOURCE(REQUEST_PARAMETER_VALUE, 2)']                                "
      + "                                                                                  "
  })
  void telemetry(List<Data> metrics) {
    // setup
    TelemetryRequestEndedHandler handler = new TelemetryRequestEndedHandler(delegate);
    IastMetricCollector collector = ctx.getMetricCollector();
    for (Data data : metrics) {
      collector.addMetric(data.metric, data.tagValue, data.value);
    }
    // when
    handler.apply(reqCtx, span);
    // then: request scoped metrics are propagated to the span
    verify(delegate).apply(reqCtx, span);
    for (Data data : metrics) {
      if (data.metric.getScope() == IastMetric.Scope.REQUEST) {
        verify(traceSegment)
          .setTagTop(
              TRACE_METRIC_PREFIX + getSpanTagValue(data.metric, data.tagValue),
              (long) data.value
          );
      }
    }
    // when
    globalCollector.prepareMetrics();
    Collection<IastMetricData> drained = globalCollector.drain();
    // then: all metrics are propagated to the global collector
    for (Data data : metrics) {
      IastMetricData drainedData = findMetric(drained, data.metric, data.tagValue);
      assertNotNull(drainedData, data.toString());
      assertEquals(data.value, drainedData.value.longValue(), data.toString());
    }
  }

  private static IastMetricData findMetric(Collection<IastMetricData> drained, IastMetric metric) {
    for (IastMetricData data : drained) {
      if (data.getMetric() == metric) {
        return data;
      }
    }
    return null;
  }

  private static IastMetricData findMetric(
      Collection<IastMetricData> drained,
      IastMetric metric,
      byte tagValue
  ) {
    for (IastMetricData data : drained) {
      if (data.getMetric() == metric && data.getTagValue() == tagValue) {
        return data;
      }
    }
    return null;
  }

  private static String getSpanTagValue(IastMetric metric, byte tagValue) {
    if (metric.getTag() == null) {
      return metric.getName();
    }
    // Tag.values is not accessible from Java, the tag arrays are the STRINGS constants
    String[] tagValues =
        metric.getTag() == SOURCE_TYPE ? SourceTypes.STRINGS : VulnerabilityTypes.STRINGS;
    return String.format(
        "%s.%s",
        metric.getName(),
        tagValues[tagValue].toLowerCase().replaceAll("\\.", "_")
    );
  }

  /**
   * Converts {@code METRIC(value)} and {@code METRIC(TAG, value)} cells to a {@link Data}, where
   * {@code TAG} is a {@link SourceTypes} or {@link VulnerabilityTypes} constant name depending on
   * the metric tag.
   */
  @TypeConverter
  public static Data toData(String cell) throws ReflectiveOperationException {
    int argsStart = cell.indexOf('(');
    assertTrue(argsStart > 0 && cell.endsWith(")"), cell);
    IastMetric metric = IastMetric.valueOf(cell.substring(0, argsStart));
    String[] args = cell.substring(argsStart + 1, cell.length() - 1).split(",");
    if (args.length == 1) {
      return new Data(metric, (byte) -1, Integer.parseInt(args[0].trim()));
    }
    Class<?> tagConstants =
        metric.getTag() == SOURCE_TYPE ? SourceTypes.class : VulnerabilityTypes.class;
    byte tagValue = tagConstants.getField(args[0].trim()).getByte(null);
    return new Data(metric, tagValue, Integer.parseInt(args[1].trim()));
  }

  public static class Data {
    final IastMetric metric;
    final byte tagValue;
    final int value;

    Data(IastMetric metric, byte tagValue, int value) {
      this.metric = metric;
      this.tagValue = tagValue;
      this.value = value;
    }

    @Override
    public String toString() {
      return "Data(" + metric + ", " + tagValue + ", " + value + ")";
    }
  }
}
