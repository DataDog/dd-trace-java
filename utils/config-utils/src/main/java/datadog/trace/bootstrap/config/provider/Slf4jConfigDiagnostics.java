package datadog.trace.bootstrap.config.provider;

import static datadog.trace.api.ConfigSetting.HIDDEN_VALUE;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Logs the configuration problems that sources and resolution find, hiding sensitive values. */
public final class Slf4jConfigDiagnostics implements ConfigDiagnostics {
  private static final Logger log = LoggerFactory.getLogger(Slf4jConfigDiagnostics.class);

  @Override
  public void invalidValue(
      String name,
      String value,
      ConfigOrigin origin,
      @Nullable Throwable cause,
      boolean sensitive) {
    if (sensitive) {
      // The cause may quote the value
      log.warn("Invalid configuration for {} from {}: '{}'", name, origin.value, HIDDEN_VALUE);
    } else {
      log.warn("Invalid configuration for {} from {}: '{}'", name, origin.value, value, cause);
    }
  }

  @Override
  public void ambiguousSpelling(
      String name, ConfigOrigin origin, String usedProperty, String ignoredProperty) {
    // TODO(CFG-16) Log at warn level once ConfigProvider reads these sources: until then, it reads
    //  its own spelling, which may not be the one used here.
    log.debug(
        "Both {} and {} set {} from {}, ignoring {}",
        usedProperty,
        ignoredProperty,
        name,
        origin.value,
        ignoredProperty);
  }

  @Override
  public void undeclaredFamilyMember(String pattern, String name) {
    log.debug("{} is not a declared member of {}", name, pattern);
  }

  @Override
  public void ignoredBuildTimeOverride(
      String name, @Nullable Object frozenValue, Object liveValue, boolean sensitive) {
    log.warn(
        "{}={} ignored: build-time setting, the native image was built with {}",
        name,
        sensitive ? HIDDEN_VALUE : liveValue,
        sensitive ? HIDDEN_VALUE : frozenValue);
  }
}
