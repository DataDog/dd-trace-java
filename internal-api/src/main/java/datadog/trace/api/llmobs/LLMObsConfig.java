package datadog.trace.api.llmobs;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The LLM Observability settings. The product switch decides whether the LLM Observability
 * instrumentations are installed, so it is build-time.
 */
@ConfigGroup
public abstract class LLMObsConfig {
  /** The key of the LLM Observability settings, to load them from a config. */
  public static final ConfigGroupKey<LLMObsConfig> LLM_OBS_CONFIG_DESC =
      LLMObsConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(LLMObsConfig.class);

  /**
   * Returns the product switch.
   *
   * @return whether LLM Observability is enabled
   */
  @ConfigKey(value = "DD_LLMOBS_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean enabled();

  @ConfigKey("DD_LLMOBS_ML_APP")
  @Nullable
  abstract String configuredMlApp();

  /**
   * Tells whether the LLM Observability data is sent to the intake directly rather than through the
   * Agent.
   *
   * @return whether agentless mode is enabled
   */
  @ConfigKey("DD_LLMOBS_AGENTLESS_ENABLED")
  public abstract boolean agentlessEnabled();

  @ConfigKey("DD_LLMOBS_SAMPLE_RATE")
  abstract double configuredSampleRate();

  /**
   * Returns the fraction of LLM Observability traces the backend retains. It is independent of APM
   * sampling: neither decision affects the other.
   *
   * @return the configured rate, or {@code 1.0} if it is outside {@code [0.0, 1.0]}
   */
  @Derived
  public double sampleRate() {
    double rate = configuredSampleRate();
    if (rate >= 0.0 && rate <= 1.0) {
      return rate;
    }
    log.warn(
        "Invalid value {} for DD_LLMOBS_SAMPLE_RATE: expected a rate between 0.0 and 1.0, falling back to 1.0.",
        rate);
    return 1.0;
  }

  /**
   * Returns the ML application of the spans that name none.
   *
   * @param serviceName the service name, used when no ML application is configured
   * @return the configured ML application, or the service name if it is unset or empty
   */
  public String mlApp(String serviceName) {
    String mlApp = configuredMlApp();
    return mlApp == null || mlApp.isEmpty() ? serviceName : mlApp;
  }
}
