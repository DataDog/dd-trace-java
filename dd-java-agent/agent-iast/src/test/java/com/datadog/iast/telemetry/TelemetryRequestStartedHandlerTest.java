package com.datadog.iast.telemetry;

import static datadog.trace.api.config.IastConfig.IAST_TELEMETRY_VERBOSITY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.IastRequestContext;
import com.datadog.iast.telemetry.taint.TaintedObjectsWithTelemetry;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.iast.telemetry.Verbosity;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import org.tabletest.junit.TableTest;

class TelemetryRequestStartedHandlerTest extends IastModuleImplJavaTestBase {
  @TableTest({
    "scenario    | verbosity   | taintedObjectsWithTelemetry",
    "mandatory   | MANDATORY   | false                      ",
    "information | INFORMATION | true                       ",
    "debug       | DEBUG       | true                       "
  })
  void requestStartedAddTheRequiredCollector(
      Verbosity verbosity,
      boolean taintedObjectsWithTelemetry
  ) {
    // given
    WithConfigExtension.injectSysConfig(IAST_TELEMETRY_VERBOSITY, verbosity.name());
    TelemetryRequestStartedHandler handler = new TelemetryRequestStartedHandler(dependencies);
    // when
    Flow<Object> flow = handler.get();
    // then
    assertEquals(Flow.Action.Noop.INSTANCE, flow.getAction());
    IastRequestContext iastCtx = assertInstanceOf(IastRequestContext.class, flow.getResult());
    assertNotNull(iastCtx.getMetricCollector());
    boolean withTelemetry = iastCtx.getTaintedObjects() instanceof TaintedObjectsWithTelemetry;
    assertEquals(taintedObjectsWithTelemetry, withTelemetry);
  }
}
