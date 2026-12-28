package com.datadog.iast.telemetry.taint;

import static datadog.trace.api.iast.telemetry.IastMetric.EXECUTED_TAINTED;
import static datadog.trace.api.iast.telemetry.IastMetric.REQUEST_TAINTED;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyByte;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Range;
import datadog.trace.api.iast.telemetry.IastMetric;
import datadog.trace.api.iast.telemetry.IastMetricCollector;
import datadog.trace.api.iast.telemetry.Verbosity;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.tabletest.junit.TableTest;

class TaintedObjectsWithTelemetryTest extends IastModuleImplJavaTestBase {

  private IastMetricCollector mockCollector;

  @BeforeEach
  void setup() {
    mockCollector = mock(IastMetricCollector.class);
    ctx.setCollector(mockCollector);
  }

  @TableTest({
    "scenario    | verbosity  ",
    "off         | OFF        ",
    "mandatory   | MANDATORY  ",
    "information | INFORMATION",
    "debug       | DEBUG      "
  })
  void requestTainted(Verbosity verbosity) {
    // given
    List<UUID> tainteds = Arrays.asList(UUID.randomUUID(), UUID.randomUUID());
    for (UUID tainted : tainteds) {
      ctx.getTaintedObjects().taint(tainted, new Range[0]);
    }
    ctx.setTaintedObjects(TaintedObjectsWithTelemetry.build(verbosity, ctx));

    // when
    ctx.getTaintedObjects().clear();

    // then
    if (REQUEST_TAINTED.isEnabled(verbosity)) {
      verify(mockCollector).addMetric(eq(REQUEST_TAINTED), anyByte(), eq(tainteds.size()));
    } else {
      verify(mockCollector, never()).addMetric(any(IastMetric.class), anyByte(), anyInt());
    }
  }

  @TableTest({
    "scenario    | verbosity  ",
    "off         | OFF        ",
    "mandatory   | MANDATORY  ",
    "information | INFORMATION",
    "debug       | DEBUG      "
  })
  void executedTainted(Verbosity verbosity) {
    // given
    ctx.setTaintedObjects(TaintedObjectsWithTelemetry.build(verbosity, ctx));

    // when
    ctx.getTaintedObjects().taint("test", new Range[0]);

    // then
    if (EXECUTED_TAINTED.isEnabled(verbosity)) {
      verify(mockCollector).addMetric(eq(EXECUTED_TAINTED), anyByte(), eq(1));
    } else {
      verify(mockCollector, never()).addMetric(any(IastMetric.class), anyByte(), anyInt());
    }
  }
}
