package datadog.trace.api.profiling;

import java.util.Locale;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public enum ProfilingEnablement {
  ENABLED(true, "manual"),
  DISABLED(false),
  AUTO(true),
  INJECTED(true),
  ARMED(true);

  private static final Logger logger = LoggerFactory.getLogger(Profiling.class);

  private final boolean active;
  private final String alias;

  ProfilingEnablement(boolean active) {
    this.active = active;
    this.alias = this.name().toLowerCase(Locale.ROOT);
  }

  ProfilingEnablement(boolean active, String alias) {
    this.active = active;
    this.alias = alias;
  }

  public boolean isActive() {
    return active;
  }

  public String getAlias() {
    return alias;
  }

  /**
   * Returns the activation, where single step instrumentation of the profiler activates it when it
   * is not otherwise enabled.
   *
   * @param enablement the configured activation
   * @param injectionEnabled the products single step instrumentation injected, or {@code null}
   * @return {@link #INJECTED} if the profiler is disabled but injected, else {@code enablement}
   */
  public static ProfilingEnablement from(
      ProfilingEnablement enablement, @Nullable String injectionEnabled) {
    if (enablement == DISABLED
        && injectionEnabled != null
        && injectionEnabled.contains("profiler")) {
      return INJECTED;
    }
    return enablement;
  }

  public static ProfilingEnablement of(String value) {
    if (value == null) {
      return DISABLED;
    }
    switch (value.toLowerCase(Locale.ROOT)) {
      case "true":
      case "1":
        return ENABLED;
      case "auto":
        return AUTO;
      case "armed":
        return ARMED;
      default:
        return DISABLED;
    }
  }

  public static void validate(String value) {
    if (value == null) {
      return;
    }
    switch (value.toLowerCase(Locale.ROOT)) {
      case "false":
      case "true":
      case "auto":
      case "armed":
        return;
      // values 1 and 0 are accepted for backwards compatibility
      case "1":
      case "0":
        return;
      default:
        logger.warn(
            "Invalid value for 'dd.profiling.enabled' (DD_PROFILING_ENABLED) detected: {}. Valid values are 'true', 'false', 'auto' and 'armed'.",
            value);
    }
  }
}
