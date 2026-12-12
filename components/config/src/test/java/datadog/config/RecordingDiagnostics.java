package datadog.config;

import java.util.ArrayList;
import java.util.List;

/** Diagnostics that record the ambiguous spellings they receive, one line per event. */
public final class RecordingDiagnostics implements ConfigDiagnostics {
  /** The recorded events, in reception order. */
  public final List<String> events = new ArrayList<>();

  @Override
  public void ambiguousSpelling(
      String name, ConfigOrigin origin, String usedProperty, String ignoredProperty) {
    this.events.add(name + " " + origin + " " + usedProperty + " " + ignoredProperty);
  }
}
