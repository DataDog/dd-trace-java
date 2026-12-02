package datadog.config;

import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/** Diagnostics that record the events they receive, one line per event. */
public final class RecordingDiagnostics implements ConfigDiagnostics {
  /** The recorded events, in reception order. */
  public final List<String> events = new ArrayList<>();

  @Override
  public void invalidValue(
      String name,
      String value,
      ConfigOrigin origin,
      @Nullable Throwable cause,
      boolean sensitive) {
    this.events.add(
        "invalid "
            + name
            + " "
            + value
            + " "
            + origin
            + " "
            + (cause == null ? null : cause.getClass().getSimpleName())
            + (sensitive ? " sensitive" : ""));
  }

  @Override
  public void ambiguousSpelling(
      String name, ConfigOrigin origin, String usedProperty, String ignoredProperty) {
    this.events.add(name + " " + origin + " " + usedProperty + " " + ignoredProperty);
  }

  @Override
  public void undeclaredFamilyMember(String pattern, String name) {
    this.events.add("undeclared " + pattern + " " + name);
  }

  @Override
  public void ignoredBuildTimeOverride(
      String name, @Nullable Object frozenValue, Object liveValue, boolean sensitive) {
    this.events.add(
        "ignored " + name + " " + frozenValue + " " + liveValue + (sensitive ? " sensitive" : ""));
  }
}
