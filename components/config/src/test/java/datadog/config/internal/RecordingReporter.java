package datadog.config.internal;

import datadog.config.ConfigOrigin;
import datadog.config.ConfigReporter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * A reporter that records each report as a line: name, sequence id, origin and value, then the
 * config id and {@code sensitive} when present. Maps are rendered with sorted keys.
 */
public final class RecordingReporter implements ConfigReporter {
  /** The recorded reports, in reception order. */
  public final List<String> reports = new ArrayList<>();

  @Override
  public void report(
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
}
