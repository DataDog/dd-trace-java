package datadog.config.sample;

import static datadog.config.Lifecycle.BUILD_TIME;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.ConfigKeyFamily;
import datadog.config.Derived;
import datadog.config.KeyFamily;
import javax.annotation.Nullable;

/** A sample group with keys of both lifecycles, a nullable key, derived values and a family. */
@ConfigGroup
public abstract class AIGuardConfig {
  public static final ConfigGroupKey<AIGuardConfig> AI_GUARD_CONFIG_DESC =
      AIGuardConfigDescriptor.INSTANCE;

  /** Product activation, decided before the application runs. */
  @ConfigKey(value = "DD_AI_GUARD_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean enabled();

  @ConfigKey("DD_AI_GUARD_ENDPOINT")
  @Nullable
  abstract String configuredEndpoint();

  @ConfigKey("DD_AI_GUARD_TIMEOUT")
  public abstract int timeout();

  @ConfigKey("DD_SITE")
  abstract String site();

  @ConfigKeyFamily(value = "DD_TRACE_{name}_ENABLED", lifecycle = BUILD_TIME)
  abstract KeyFamily<Boolean> integrationToggles();

  /** Returns the evaluation endpoint: the configured one, or the one of the site. */
  @Derived
  public String endpoint() {
    String endpoint = configuredEndpoint();
    return endpoint == null || endpoint.trim().isEmpty()
        ? "https://app." + site() + "/api/v2/ai-guard"
        : endpoint;
  }

  /** Tells whether AI Guard instruments OpenAI clients: only reads build-time settings. */
  @Derived
  public boolean openAiEnabled() {
    return enabled() && integrationToggles().get("openai", true);
  }
}
