package datadog.trace.api.propagation;

import static datadog.trace.api.config.TracerConfig.TRACE_BAGGAGE_MAX_BYTES;
import static datadog.trace.api.config.TracerConfig.TRACE_BAGGAGE_MAX_ITEMS;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.api.TracePropagationBehaviorExtract;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The trace propagation settings: the propagation styles, as set, the B3 padding, the extraction
 * behavior, the {@code x-datadog-tags} limit and the baggage limits and tags.
 */
@ConfigGroup
public abstract class PropagationConfig {
  /** The key of the trace propagation settings, to load them from a config. */
  public static final ConfigGroupKey<PropagationConfig> PROPAGATION_CONFIG_DESC =
      PropagationConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(PropagationConfig.class);

  /**
   * Returns the propagation styles to extract and inject, as set. {@link
   * datadog.trace.api.Config#getTracePropagationStylesToExtract()} and {@link
   * datadog.trace.api.Config#getTracePropagationStylesToInject()} parse them and apply their
   * precedence.
   *
   * @return the comma-separated style names, or an empty string if unset
   */
  @ConfigKey("DD_TRACE_PROPAGATION_STYLE")
  public abstract String configuredStyle();

  /**
   * Returns the propagation styles to extract, as set.
   *
   * @return the comma-separated style names, or an empty string if unset
   */
  @ConfigKey("DD_TRACE_PROPAGATION_STYLE_EXTRACT")
  public abstract String configuredStyleExtract();

  /**
   * Returns the propagation styles to inject, as set.
   *
   * @return the comma-separated style names, or an empty string if unset
   */
  @ConfigKey("DD_TRACE_PROPAGATION_STYLE_INJECT")
  public abstract String configuredStyleInject();

  /**
   * Returns the deprecated propagation styles to extract, as set.
   *
   * @return the comma or whitespace separated style names, or an empty string if unset
   */
  @ConfigKey("DD_PROPAGATION_STYLE_EXTRACT")
  public abstract String configuredDeprecatedStyleExtract();

  /**
   * Returns the deprecated propagation styles to inject, as set.
   *
   * @return the comma or whitespace separated style names, or an empty string if unset
   */
  @ConfigKey("DD_PROPAGATION_STYLE_INJECT")
  public abstract String configuredDeprecatedStyleInject();

  /**
   * Tells whether the B3 trace and span identifiers are padded to their full length.
   *
   * @return whether the B3 padding is enabled
   */
  @ConfigKey("DD_TRACE_PROPAGATION_STYLE_B3_PADDING_ENABLED")
  public abstract boolean b3PaddingEnabled();

  /**
   * Returns what the tracer does with an extracted context.
   *
   * @return the extraction behavior
   */
  @ConfigKey("DD_TRACE_PROPAGATION_BEHAVIOR_EXTRACT")
  public abstract TracePropagationBehaviorExtract behaviorExtract();

  /**
   * Tells whether the extraction stops at the first valid context.
   *
   * @return whether the first extracted context wins
   */
  @ConfigKey("DD_TRACE_PROPAGATION_EXTRACT_FIRST")
  public abstract boolean extractFirst();

  /**
   * Returns the maximum length of the {@code x-datadog-tags} header.
   *
   * @return the maximum length, {@code 0} to disable the propagation of the tags
   */
  @ConfigKey("DD_TRACE_X_DATADOG_TAGS_MAX_LENGTH")
  public abstract int xDatadogTagsMaxLength();

  @ConfigKey("DD_TRACE_BAGGAGE_MAX_ITEMS")
  abstract int configuredBaggageMaxItems();

  @ConfigKey("DD_TRACE_BAGGAGE_MAX_BYTES")
  abstract int configuredBaggageMaxBytes();

  /**
   * Returns the baggage keys added as span tags.
   *
   * @return the keys, {@code *} for all of them
   */
  @ConfigKey("DD_TRACE_BAGGAGE_TAG_KEYS")
  public abstract List<String> baggageTagKeys();

  /**
   * Tells whether the names of the extracted headers are logged.
   *
   * @return whether the header names are logged
   */
  @ConfigKey("DD_PROPAGATION_EXTRACT_LOG_HEADER_NAMES_ENABLED")
  public abstract boolean logExtractHeaderNamesEnabled();

  /**
   * Returns the maximum number of baggage items. A negative value logs a warning.
   *
   * @return the maximum number of items, {@code 0} if negative, which disables the baggage
   */
  @Derived
  public int baggageMaxItems() {
    return nonNegativeBaggageLimit(TRACE_BAGGAGE_MAX_ITEMS, configuredBaggageMaxItems());
  }

  /**
   * Returns the maximum size of the baggage. A negative value logs a warning.
   *
   * @return the maximum size, in bytes, {@code 0} if negative, which disables the baggage
   */
  @Derived
  public int baggageMaxBytes() {
    return nonNegativeBaggageLimit(TRACE_BAGGAGE_MAX_BYTES, configuredBaggageMaxBytes());
  }

  private static int nonNegativeBaggageLimit(String setting, int value) {
    if (value < 0) {
      log.warn("Invalid {}: {}. The value must not be negative. Disabling baggage", setting, value);
      return 0;
    }
    return value;
  }
}
