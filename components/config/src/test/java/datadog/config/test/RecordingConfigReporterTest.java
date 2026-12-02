package datadog.config.test;

import static datadog.config.ConfigOrigin.CALCULATED;
import static datadog.config.ConfigOrigin.ENV;
import static datadog.config.ConfigOrigin.FLEET_STABLE_CONFIG;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RecordingConfigReporterTest {
  @Test
  void recordsReportsAsLines() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();
    Map<String, String> tags = new HashMap<>();
    tags.put("team", "apm");
    tags.put("env", "prod");

    reporter.report("DD_SITE", "datad0g.com", ENV, 2, null, false);
    reporter.report("DD_API_KEY", "secret", FLEET_STABLE_CONFIG, 3, "config-1", true);
    reporter.report("DD_TAGS", tags, CALCULATED, 4, null, false);

    assertEquals(
        asList(
            "DD_SITE 2 ENV datad0g.com",
            "DD_API_KEY 3 FLEET_STABLE_CONFIG secret config-1 sensitive",
            "DD_TAGS 4 CALCULATED {env=prod, team=apm}"),
        reporter.reports());
  }

  @Test
  void returnsCopiesOfReports() {
    RecordingConfigReporter reporter = new RecordingConfigReporter();
    List<String> reports = reporter.reports();

    reporter.report("DD_SITE", "datad0g.com", ENV, 2, null, false);

    assertTrue(reports.isEmpty());
    assertEquals(1, reporter.reports().size());
  }
}
