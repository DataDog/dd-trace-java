package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.TemplateRowReportTest.EVERY_FILE;
import static datadog.trace.civisibility.coverage.probe.TemplateRowReportTest.FIXTURES;
import static datadog.trace.civisibility.coverage.probe.TemplateRowReportTest.pull;
import static datadog.trace.civisibility.coverage.probe.TemplateRowReportTest.runRow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.coverage.SuiteSetupWindow;
import datadog.trace.api.civisibility.coverage.TestPreparationWindow;
import datadog.trace.api.civisibility.telemetry.NoOpMetricCollector;
import org.junit.jupiter.api.Test;

/**
 * Without per-test line coverage, the windows are never enabled, so the rows of a test template are
 * not held and name no data source scope. Forked: other tests enable the windows for good.
 */
class TemplateRowsWithoutWindowsForkedTest {

  @Test
  void rowsOfATemplateAreNotHeldAndNameNoScope() {
    try (CarrierSpans carrierSpans = new CarrierSpans()) {
      FixtureLoader loader = new FixtureLoader(null, FIXTURES);
      CoverageStore.Factory factory =
          new ProbeCoverageStore.Factory(NoOpMetricCollector.INSTANCE, EVERY_FILE);
      Object template = new Object();
      SuiteSetupWindow.open(template, null, true, true);
      int argument = pull(loader, 0);
      SuiteSetupWindow.handOver(template);
      TestPreparationWindow.open(null, template);
      CoverageStore row = factory.create(null);
      runRow(loader, argument);
      assertTrue(row.report(DDTraceId.from(7), 8L, 9L));
      pull(loader, 1);
      SuiteSetupWindow.handOver(template);
      SuiteSetupWindow.endEnumeration();
      SuiteSetupWindow.finish(template);

      assertNull(row.getDataSourceScope());
      assertNotNull(row.getReport());
      assertTrue(carrierSpans.carried().isEmpty());
    }
  }
}
