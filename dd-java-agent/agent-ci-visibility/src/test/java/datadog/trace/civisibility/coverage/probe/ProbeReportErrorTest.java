package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.FIXTURES;
import static datadog.trace.civisibility.coverage.probe.ConcurrentWorkloads.run;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.civisibility.coverage.CoverageStore;
import datadog.trace.api.civisibility.telemetry.CiVisibilityDistributionMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricCollector;
import datadog.trace.civisibility.source.SourcePathResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A report that cannot be built, on the thread that writes the test's span, is dropped without
 * throwing, so that the span is still written, and it is not built again.
 */
@ExtendWith(NoDroppedEntries.class)
class ProbeReportErrorTest {

  @Test
  void reportThatCannotBeBuiltIsDroppedOnce() {
    CiVisibilityMetricCollector metrics = mock(CiVisibilityMetricCollector.class);
    doThrow(new NoClassDefFoundError("injected"))
        .when(metrics)
        .add(eq(CiVisibilityDistributionMetric.CODE_COVERAGE_FILES), anyInt());
    CoverageStore.Factory factory =
        new ProbeCoverageStore.Factory(metrics, mock(SourcePathResolver.class));
    FixtureLoader loader = new FixtureLoader(null, FIXTURES);

    CoverageStore store = factory.create(null);
    run(loader, 0);

    assertTrue(store.report(DDTraceId.ONE, 1L, 2L), "the test ran code");
    assertNull(store.getReport());
    assertNull(store.getReport());
    verify(metrics, times(1)).add(eq(CiVisibilityDistributionMetric.CODE_COVERAGE_FILES), anyInt());
  }
}
