package datadog.trace.api.appsec;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Resolution.FIRST_NOT_BLANK;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.api.ProductActivation;
import datadog.trace.api.UserIdCollectionMode;
import javax.annotation.Nullable;

/**
 * The Application Security Management settings: the activation, the WAF, the blocking responses,
 * the user tracking, the request body and stack trace limits, and the RASP switch. The activation
 * and the RASP switch decide which instrumentations are applied, so they are build-time.
 */
@ConfigGroup
public abstract class AppSecConfig {
  /** The key of the AppSec settings, to load them from a config. */
  public static final ConfigGroupKey<AppSecConfig> APP_SEC_CONFIG_DESC =
      AppSecConfigDescriptor.INSTANCE;

  @ConfigKey(value = "DD_APPSEC_ENABLED", lifecycle = BUILD_TIME, resolution = FIRST_NOT_BLANK)
  abstract String configuredEnabled();

  /**
   * Tells whether the RASP protections are applied, when AppSec is fully enabled.
   *
   * @return whether RASP is enabled
   */
  @ConfigKey(value = "DD_APPSEC_RASP_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean raspEnabled();

  @ConfigKey("DD_APPSEC_RULES")
  abstract String configuredRulesFile();

  /**
   * Returns the largest number of traces with AppSec events kept per second.
   *
   * @return the number of traces, or zero or less for no limit
   */
  @ConfigKey("DD_APPSEC_TRACE_RATE_LIMIT")
  public abstract int traceRateLimit();

  /**
   * Tells whether the WAF metrics are reported on the spans.
   *
   * @return whether the WAF metrics are enabled
   */
  @ConfigKey("DD_APPSEC_WAF_METRICS")
  public abstract boolean wafMetrics();

  /**
   * Returns the time budget of a WAF run.
   *
   * @return the timeout, in microseconds
   */
  @ConfigKey("DD_APPSEC_WAF_TIMEOUT")
  public abstract int wafTimeout();

  /**
   * Returns how AppSec was onboarded, which is only reported in the configuration telemetry.
   *
   * @return the onboarding, or the empty string if unset
   */
  @ConfigKey("DD_APPSEC_AGENTIC_ONBOARDING")
  public abstract String agenticOnboarding();

  /**
   * Returns the regular expression of the parameter keys whose values the WAF obfuscates.
   *
   * @return the regular expression, or {@code null} for the WAF default
   */
  @ConfigKey("DD_APPSEC_OBFUSCATION_PARAMETER_KEY_REGEXP")
  @Nullable
  public abstract String obfuscationParameterKeyRegexp();

  /**
   * Returns the regular expression of the parameter values the WAF obfuscates.
   *
   * @return the regular expression, or {@code null} for the WAF default
   */
  @ConfigKey("DD_APPSEC_OBFUSCATION_PARAMETER_VALUE_REGEXP")
  @Nullable
  public abstract String obfuscationParameterValueRegexp();

  @ConfigKey("DD_APPSEC_HTTP_BLOCKED_TEMPLATE_HTML")
  abstract String configuredHttpBlockedTemplateHtml();

  @ConfigKey("DD_APPSEC_HTTP_BLOCKED_TEMPLATE_JSON")
  abstract String configuredHttpBlockedTemplateJson();

  /**
   * Returns the header that holds the client IP, when {@code DD_TRACE_CLIENT_IP_HEADER} is unset.
   *
   * @return the header, or {@code null} if unset
   */
  @ConfigKey("DD_APPSEC_IPHEADER")
  @Nullable
  public abstract String ipHeader();

  @ConfigKey(value = "DD_APPSEC_AUTO_USER_INSTRUMENTATION_MODE", resolution = FIRST_NOT_BLANK)
  @Nullable
  abstract String autoUserInstrumentationMode();

  @ConfigKey(value = "DD_APPSEC_AUTOMATED_USER_EVENTS_TRACKING", resolution = FIRST_NOT_BLANK)
  @Nullable
  abstract String automatedUserEventsTracking();

  /**
   * Returns the largest size of a request or response body that AppSec parses.
   *
   * @return the size, in bytes
   */
  @ConfigKey("DD_APPSEC_BODY_PARSING_SIZE_LIMIT")
  public abstract int bodyParsingSizeLimit();

  /**
   * Returns the largest number of bytes of an uploaded file that AppSec inspects.
   *
   * <p>The multipart helpers read it when they initialize, which a native image does at build time.
   *
   * @return the number of bytes
   */
  @ConfigKey(value = "DD_APPSEC_MAX_FILE_CONTENT_BYTES", lifecycle = BUILD_TIME)
  public abstract int maxFileContentBytes();

  /**
   * Returns the largest number of uploaded files of a request that AppSec inspects.
   *
   * <p>The multipart helpers read it when they initialize, which a native image does at build time.
   *
   * @return the number of files
   */
  @ConfigKey(value = "DD_APPSEC_MAX_FILE_CONTENT_COUNT", lifecycle = BUILD_TIME)
  public abstract int maxFileContentCount();

  /**
   * Tells whether the stack traces of the exploits are reported. {@code
   * DD_APPSEC_STACKTRACE_ENABLED} is an alias of the key.
   *
   * @return whether the stack traces are reported
   */
  @ConfigKey("DD_APPSEC_STACK_TRACE_ENABLED")
  public abstract boolean stackTraceEnabled();

  /**
   * Returns the largest number of stack traces reported for a request. {@code
   * DD_APPSEC_MAX_STACKTRACES} is an alias of the key.
   *
   * @return the number of stack traces
   */
  @ConfigKey("DD_APPSEC_MAX_STACK_TRACES")
  public abstract int maxStackTraces();

  /**
   * Returns the largest number of frames of a reported stack trace. {@code
   * DD_APPSEC_MAX_STACKTRACE_DEPTH} is an alias of the key.
   *
   * @return the number of frames
   */
  @ConfigKey("DD_APPSEC_MAX_STACK_TRACE_DEPTH")
  public abstract int maxStackTraceDepth();

  /**
   * Returns the activation that {@code DD_APPSEC_ENABLED} selects. Remote Configuration can
   * activate an inactive AppSec, which is the default.
   *
   * @return the activation
   */
  @Derived
  public ProductActivation activation() {
    return ProductActivation.fromString(configuredEnabled());
  }

  /**
   * Returns the file of the WAF rules that replace the default ones.
   *
   * @return the file path, or {@code null} for the default rules
   */
  @Derived
  @Nullable
  public String rulesFile() {
    return nullIfEmpty(configuredRulesFile());
  }

  /**
   * Returns the file of the HTML response template of the blocked requests.
   *
   * @return the file path, or {@code null} for the default template
   */
  @Derived
  @Nullable
  public String httpBlockedTemplateHtml() {
    return nullIfEmpty(configuredHttpBlockedTemplateHtml());
  }

  /**
   * Returns the file of the JSON response template of the blocked requests.
   *
   * @return the file path, or {@code null} for the default template
   */
  @Derived
  @Nullable
  public String httpBlockedTemplateJson() {
    return nullIfEmpty(configuredHttpBlockedTemplateJson());
  }

  /**
   * Returns how the user IDs of the automated user events are collected. {@code
   * DD_APPSEC_AUTO_USER_INSTRUMENTATION_MODE} wins over the deprecated {@code
   * DD_APPSEC_AUTOMATED_USER_EVENTS_TRACKING}.
   *
   * @return the collection mode
   */
  @Derived
  public UserIdCollectionMode userIdCollectionMode() {
    return UserIdCollectionMode.of(autoUserInstrumentationMode(), automatedUserEventsTracking());
  }

  @Nullable
  private static String nullIfEmpty(String value) {
    return value.isEmpty() ? null : value;
  }
}
