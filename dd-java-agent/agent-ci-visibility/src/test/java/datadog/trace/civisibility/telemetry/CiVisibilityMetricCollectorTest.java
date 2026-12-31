package datadog.trace.civisibility.telemetry;

import static datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric.CODE_COVERAGE_ERRORS;
import static datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric.ITR_FORCED_RUN;
import static datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric.ITR_SKIPPED;
import static datadog.trace.api.civisibility.telemetry.CiVisibilityDistributionMetric.ENDPOINT_PAYLOAD_BYTES;
import static datadog.trace.api.civisibility.telemetry.CiVisibilityDistributionMetric.GIT_COMMAND_MS;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric;
import datadog.trace.api.civisibility.telemetry.CiVisibilityMetricData;
import datadog.trace.api.civisibility.telemetry.TagValue;
import datadog.trace.api.civisibility.telemetry.tag.Endpoint;
import datadog.trace.api.civisibility.telemetry.tag.EventType;
import datadog.trace.api.civisibility.telemetry.tag.Library;
import datadog.trace.api.telemetry.MetricCollector.DistributionSeriesPoint;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;

class CiVisibilityMetricCollectorTest {
  @Test
  void testDistributionMetricSubmission() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when
    collector.add(ENDPOINT_PAYLOAD_BYTES, 123, Endpoint.CODE_COVERAGE);
    collector.prepareMetrics();
    Collection<DistributionSeriesPoint> metrics = collector.drainDistributionSeries();
    // then
    assertDistributionPoints(singletonList(payloadBytesPoint(123)), metrics);
  }

  @Test
  void testDistributionMetricsAreNotAggregated() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when
    collector.add(ENDPOINT_PAYLOAD_BYTES, 123, Endpoint.CODE_COVERAGE);
    collector.add(ENDPOINT_PAYLOAD_BYTES, 456, Endpoint.CODE_COVERAGE);
    collector.prepareMetrics();
    Collection<DistributionSeriesPoint> metrics = collector.drainDistributionSeries();
    // then
    assertDistributionPoints(asList(payloadBytesPoint(123), payloadBytesPoint(456)), metrics);
  }

  @Test
  void testCountMetricSubmission() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when
    collector.add(CODE_COVERAGE_ERRORS, 123);
    collector.prepareMetrics();
    Collection<CiVisibilityMetricData> metrics = collector.drain();
    // then
    assertCountMetrics(
        singletonList(new CiVisibilityMetricData(CODE_COVERAGE_ERRORS.getName(), 123)),
        metrics
    );
  }

  @Test
  void testCountMetricAggregation() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when
    collector.add(CODE_COVERAGE_ERRORS, 123);
    collector.add(CODE_COVERAGE_ERRORS, 123);
    collector.prepareMetrics();
    Collection<CiVisibilityMetricData> metrics = collector.drain();
    // then
    assertCountMetrics(
        singletonList(new CiVisibilityMetricData(CODE_COVERAGE_ERRORS.getName(), 246)),
        metrics
    );
  }

  @Test
  void testCountMetricsSubmittedInDifferentCyclesAreNotAggregated() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when
    collector.add(CODE_COVERAGE_ERRORS, 123);
    collector.prepareMetrics();

    collector.add(CODE_COVERAGE_ERRORS, 123);
    collector.prepareMetrics();

    Collection<CiVisibilityMetricData> metrics = collector.drain();
    // then
    String metricName = CODE_COVERAGE_ERRORS.getName();
    assertCountMetrics(
        asList(
            new CiVisibilityMetricData(metricName, 123),
            new CiVisibilityMetricData(metricName, 123)
        ),
        metrics
    );
  }

  @Test
  void testCountMetricsWithDifferentTagsAreNotAggregated() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when
    collector.add(ITR_FORCED_RUN, 123, EventType.MODULE);
    collector.add(ITR_FORCED_RUN, 456, EventType.SESSION);
    collector.prepareMetrics();

    Collection<CiVisibilityMetricData> metrics = collector.drain();
    // then
    String metricName = ITR_FORCED_RUN.getName();
    assertCountMetrics(
        asList(
            new CiVisibilityMetricData(metricName, 123, EventType.MODULE),
            new CiVisibilityMetricData(metricName, 456, EventType.SESSION)
        ),
        metrics
    );
  }

  @Test
  void testDifferentCountMetricsAreNotAggregated() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when
    collector.add(ITR_FORCED_RUN, 123, EventType.MODULE);
    collector.add(ITR_SKIPPED, 456, EventType.MODULE);
    collector.prepareMetrics();

    Collection<CiVisibilityMetricData> metrics = collector.drain();
    // then
    assertEquals(2, metrics.size());
    assertContainsCountMetric(
        metrics,
        new CiVisibilityMetricData(ITR_FORCED_RUN.getName(), 123, EventType.MODULE)
    );
    assertContainsCountMetric(
        metrics,
        new CiVisibilityMetricData(ITR_SKIPPED.getName(), 456, EventType.MODULE)
    );
  }

  @Test
  void testExceptionIsThrownWhenADistributionMetricIsTaggedWithATagThatIsNotAllowedForIt() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when / then
    assertThrows(IllegalArgumentException.class, () -> collector.add(
        GIT_COMMAND_MS,
        123,
        Library.JACOCO
    ));
  }

  @Test
  void testExceptionIsThrownWhenACountMetricIsTaggedWithATagThatIsNotAllowedForIt() {
    // setup
    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // when / then
    assertThrows(IllegalArgumentException.class, () -> collector.add(
        ITR_FORCED_RUN,
        123,
        Library.JACOCO
    ));
  }

  /**
   * This test enumerates a few different tag combinations for every metric, then submits a metric
   * count for each one. The goal is to ensure that index calculation logic and card-marking are
   * done right.
   */
  @Test
  void testSubmissionOfDifferentCountMetricPairs() {
    // setup
    List<PossibleMetric> possibleMetrics = new ArrayList<>();

    for (CiVisibilityCountMetric metric : CiVisibilityCountMetric.values()) {
      Class<? extends TagValue>[] metricTags = metric.getTags();
      // limiting the number of combinations to avoid OOM/timeout
      int cartesianProductSizeLimit = 20;
      for (TagValue[] tags : cartesianProduct(metricTags, cartesianProductSizeLimit)) {
        // iterate over combinations of metric tags
        possibleMetrics.add(new PossibleMetric(metric, tags));
      }
    }

    CiVisibilityMetricCollectorImpl collector = new CiVisibilityMetricCollectorImpl();
    // expect
    for (int firstIndex = 0; firstIndex < possibleMetrics.size() - 1; firstIndex++) {
      PossibleMetric firstMetric = possibleMetrics.get(firstIndex);
      for (int secondIndex = firstIndex + 1; secondIndex < possibleMetrics.size(); secondIndex++) {
        PossibleMetric secondMetric = possibleMetrics.get(secondIndex);
        // deriving metric values from indices (as indices are unique, it's convenient to check that
        // every metric has the correct value when drained)
        // +1 is needed because 0 cannot be used as a metric value - metrics with value 0 are not
        // submitted
        int firstMetricValue = firstIndex + 1;
        int secondMetricValue = secondIndex + 1;

        collector.add(firstMetric.metric, firstMetricValue, firstMetric.tags);
        collector.add(secondMetric.metric, secondMetricValue, secondMetric.tags);
        collector.prepareMetrics();

        Collection<CiVisibilityMetricData> metrics = collector.drain();
        assertEquals(2, metrics.size());
        assertContainsCountMetric(
            metrics,
            new CiVisibilityMetricData(
                firstMetric.metric.getName(),
                firstMetricValue,
                firstMetric.tags
            )
        );
        assertContainsCountMetric(
            metrics,
            new CiVisibilityMetricData(
                secondMetric.metric.getName(),
                secondMetricValue,
                secondMetric.tags
            )
        );
      }
    }
  }

  private static void assertDistributionPoints(
      List<DistributionSeriesPoint> expected,
      Collection<DistributionSeriesPoint> actual
  ) {
    assertEquals(expected, actual);
    List<DistributionSeriesPoint> actualList = new ArrayList<>(actual);
    for (int i = 0; i < expected.size(); i++) {
      assertEquals(expected.get(i).value, actualList.get(i).value);
    }
  }

  private static void assertCountMetrics(
      List<CiVisibilityMetricData> expected,
      Collection<CiVisibilityMetricData> actual
  ) {
    assertEquals(expected, actual);
    List<CiVisibilityMetricData> actualList = new ArrayList<>(actual);
    for (int i = 0; i < expected.size(); i++) {
      assertEquals(expected.get(i).value, actualList.get(i).value);
    }
  }

  private static void assertContainsCountMetric(
      Collection<CiVisibilityMetricData> actual,
      CiVisibilityMetricData expected
  ) {
    for (CiVisibilityMetricData metric : actual) {
      if (expected.equals(metric) && Objects.equals(expected.value, metric.value)) {
        return;
      }
    }
    fail("Expected " + expected + " in " + actual);
  }

  private static DistributionSeriesPoint payloadBytesPoint(int value) {
    return new DistributionSeriesPoint(
        ENDPOINT_PAYLOAD_BYTES.getName(),
        true,
        "civisibility",
        value,
        singletonList(Endpoint.CODE_COVERAGE.asString())
    );
  }

  private static Collection<TagValue[]> cartesianProduct(
      Class<? extends TagValue>[] sets,
      int sizeLimit
  ) {
    Collection<TagValue[]> tuples = new ArrayList<>();
    cartesianProductBacktrack(sets, tuples, new ArrayDeque<>(), 0, sizeLimit);
    return tuples;
  }

  private static void cartesianProductBacktrack(
      Class<? extends TagValue>[] sets,
      Collection<TagValue[]> tuples,
      Deque<TagValue> currentTuple,
      int offset,
      int sizeLimit
  ) {
    if (tuples.size() >= sizeLimit) {
      return;
    }

    if (offset == sets.length) {
      int elementIndex = 0;
      TagValue[] tuple = new TagValue[currentTuple.size()];
      for (TagValue element : currentTuple) {
        tuple[tuple.length - ++elementIndex] = element;
      }
      tuples.add(tuple);
      return;
    }
    // a branch where we omit current tag
    cartesianProductBacktrack(sets, tuples, currentTuple, offset + 1, sizeLimit);

    for (TagValue element : sets[offset].getEnumConstants()) {
      currentTuple.push(element);
      cartesianProductBacktrack(sets, tuples, currentTuple, offset + 1, sizeLimit);
      currentTuple.pop();
    }
  }

  private static final class PossibleMetric {
    private final CiVisibilityCountMetric metric;
    private final TagValue[] tags;

    PossibleMetric(CiVisibilityCountMetric metric, TagValue[] tags) {
      this.metric = metric;
      this.tags = tags;
    }
  }
}
