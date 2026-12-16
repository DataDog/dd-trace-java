package datadog.trace.api.aiguard;

import static datadog.trace.util.Strings.isBlank;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import javax.annotation.Nullable;

/** The AI Guard settings. */
@ConfigGroup
public abstract class AIGuardConfig {
  /** The key of the AI Guard settings, to load them from a config. */
  public static final ConfigGroupKey<AIGuardConfig> AI_GUARD_CONFIG_DESC =
      AIGuardConfigDescriptor.INSTANCE;

  /**
   * Tells whether AI Guard is enabled.
   *
   * @return {@code true} if AI Guard is enabled
   */
  @ConfigKey("DD_AI_GUARD_ENABLED")
  public abstract boolean enabled();

  @ConfigKey("DD_AI_GUARD_ENDPOINT")
  @Nullable
  abstract String configuredEndpoint();

  /**
   * Returns the timeout of the evaluation requests.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_AI_GUARD_TIMEOUT")
  public abstract int timeout();

  /**
   * Returns the maximum length of the message contents reported in the {@code ai_guard} span.
   *
   * @return the maximum length, in characters
   */
  @ConfigKey("DD_AI_GUARD_MAX_CONTENT_SIZE")
  public abstract int maxContentSize();

  /**
   * Returns the maximum number of messages reported in the {@code ai_guard} span.
   *
   * @return the maximum number of messages, the most recent ones being kept
   */
  @ConfigKey("DD_AI_GUARD_MAX_MESSAGES_LENGTH")
  public abstract int maxMessagesLength();

  /**
   * Tells whether the tracer applies the redaction the AI Guard service asks for. It is a kill
   * switch: when {@code false}, the tracer never redacts, even when the evaluation response asks
   * for it.
   *
   * @return {@code true} if redaction is enabled
   */
  @ConfigKey("DD_AI_GUARD_REDACTION_ENABLED")
  public abstract boolean redactionEnabled();

  @ConfigKey("DD_SITE")
  abstract String site();

  /**
   * Returns the base URL of the AI Guard API, which evaluation requests extend with {@code
   * /evaluate}: the configured one, or the one of the site.
   *
   * @return the base URL
   */
  @Derived
  public String endpoint() {
    String endpoint = configuredEndpoint();
    return isBlank(endpoint) ? "https://app." + site() + "/api/v2/ai-guard" : endpoint;
  }
}
