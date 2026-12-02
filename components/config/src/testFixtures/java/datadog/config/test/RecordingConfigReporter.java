package datadog.config.test;

import datadog.config.ConfigOrigin;
import datadog.config.ConfigReporter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * A reporter that records each report as a line: the key, the sequence id, the origin and the
 * value, then the configuration id and {@code sensitive} when present, such as {@code DD_SITE 2
 * CODE datad0g.com}. Maps are rendered with sorted keys. Thread-safe.
 */
public final class RecordingConfigReporter implements ConfigReporter {
  private final List<String> reports = new ArrayList<>();

  @Override
  public synchronized void report(
      String name,
      @Nullable Object value,
      ConfigOrigin origin,
      int seqId,
      @Nullable String configId,
      boolean sensitive) {
    StringBuilder report = new StringBuilder();
    report.append(name).append(' ').append(seqId).append(' ').append(origin).append(' ');
    report.append(value instanceof Map ? new TreeMap<>((Map<?, ?>) value) : value);
    if (configId != null) {
      report.append(' ').append(configId);
    }
    if (sensitive) {
      report.append(" sensitive");
    }
    this.reports.add(report.toString());
  }

  /**
   * Returns the recorded reports.
   *
   * @return a copy of the reports, in reception order
   */
  public synchronized List<String> reports() {
    return new ArrayList<>(this.reports);
  }
}
