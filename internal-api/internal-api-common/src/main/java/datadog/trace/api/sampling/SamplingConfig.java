package datadog.trace.api.sampling;

import static datadog.config.Resolution.MERGE;
import static java.util.Collections.emptyMap;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The trace and span sampling settings, as set: the priority sampling, the sampling rules, the
 * default sample rate and the rate limit. Remote Configuration can override some of them at
 * runtime.
 */
@ConfigGroup
public abstract class SamplingConfig {
  /** The key of the sampling settings, to load them from a config. */
  public static final ConfigGroupKey<SamplingConfig> SAMPLING_CONFIG_DESC =
      SamplingConfigDescriptor.INSTANCE;

  /**
   * Tells whether the sampling priority is set on traces.
   *
   * @return whether the priority sampling is enabled
   */
  @ConfigKey("DD_PRIORITY_SAMPLING")
  public abstract boolean prioritySamplingEnabled();

  /**
   * Returns the sampling decision forced on every trace when no rule or sample rate is set.
   *
   * @return {@code keep} or {@code drop}, in any case, to force the decision, or {@code null} if
   *     unset
   */
  @ConfigKey("DD_PRIORITY_SAMPLING_FORCE")
  @Nullable
  public abstract String prioritySamplingForce();

  @ConfigKey(value = "DD_TRACE_SAMPLING_SERVICE_RULES", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredServiceRules();

  @ConfigKey(value = "DD_TRACE_SAMPLING_OPERATION_RULES", resolution = MERGE)
  @Nullable
  abstract Map<String, String> configuredOperationRules();

  /**
   * Returns the trace sampling rules.
   *
   * @return the rules, as a JSON array, or {@code null} if unset
   */
  // TODO(CFG-5) Declare no default in the registry, which declares an empty string: an unset value
  //  means no rule. Until then, the key defaults to unset.
  @ConfigKey(value = "DD_TRACE_SAMPLING_RULES", defaultMethod = "unsetString")
  @Nullable
  public abstract String traceSamplingRules();

  /**
   * Returns the sample rate of the traces that no rule matches.
   *
   * @return the rate, between {@code 0} and {@code 1}, or {@code null} if unset
   */
  @ConfigKey("DD_TRACE_SAMPLE_RATE")
  @Nullable
  public abstract Double traceSampleRate();

  /**
   * Returns the maximum number of traces kept per second by the sampling rules and sample rate.
   *
   * @return the limit, in traces per second
   */
  @ConfigKey("DD_TRACE_RATE_LIMIT")
  public abstract int traceRateLimit();

  /**
   * Returns the single span sampling rules.
   *
   * @return the rules, as a JSON array, or {@code null} if unset
   */
  @ConfigKey("DD_SPAN_SAMPLING_RULES")
  @Nullable
  public abstract String spanSamplingRules();

  /**
   * Returns the file of the single span sampling rules, used when the rules are not set.
   *
   * @return the path of the file, or {@code null} if unset
   */
  @ConfigKey("DD_SPAN_SAMPLING_RULES_FILE")
  @Nullable
  public abstract String spanSamplingRulesFile();

  /**
   * Tells whether the check of the sampling mechanisms that go with the sampling priorities is
   * disabled.
   *
   * @return whether the validation is disabled
   */
  @ConfigKey("DD_TRACE_SAMPLING_MECHANISM_VALIDATION_DISABLED")
  public abstract boolean mechanismValidationDisabled();

  /**
   * Returns the sample rates per service, merged from every source.
   *
   * @return the unmodifiable rates, by service name
   */
  @Derived
  public Map<String, String> serviceRules() {
    Map<String, String> rules = configuredServiceRules();
    return rules != null ? rules : emptyMap();
  }

  /**
   * Returns the sample rates per operation, merged from every source.
   *
   * @return the unmodifiable rates, by operation name
   */
  @Derived
  public Map<String, String> operationRules() {
    Map<String, String> rules = configuredOperationRules();
    return rules != null ? rules : emptyMap();
  }

  @Nullable
  static String unsetString() {
    return null;
  }
}
