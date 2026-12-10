package datadog.trace.api.iast;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.Resolution.FIRST_NOT_BLANK;
import static datadog.config.internal.ValueParsing.parseList;
import static datadog.trace.api.iast.IastDetectionMode.UNLIMITED;
import static java.util.Arrays.asList;
import static java.util.Collections.unmodifiableSet;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.config.ValueParser;
import datadog.trace.api.ProductActivation;
import datadog.trace.api.iast.telemetry.Verbosity;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * The Interactive Application Security Testing settings: the activation, the detection limits, the
 * weak cryptography detection, the redaction and truncation of the evidences, and the call site
 * options. The activation, the detection mode, the experimental propagation and the anonymous
 * classes switch decide which instrumentations are applied, so they are build-time.
 */
@ConfigGroup
public abstract class IastConfig {
  // The defaults come before the key: initializing the descriptor reads them.
  private static final Set<String> DEFAULT_WEAK_HASH_ALGORITHMS =
      unmodifiableSet(new HashSet<>(asList("SHA1", "SHA-1", "MD2", "MD5", "RIPEMD128", "MD4")));
  // The Triple DES alternatives account for the JCA cipher parser's use of String#trim() on the
  // algorithm name.
  private static final String DEFAULT_WEAK_CIPHER_ALGORITHMS =
      "^(?:PBEWITH(?:HMACSHA(?:2(?:24ANDAES_(?:128|256)|56ANDAES_(?:128|256))|384ANDAES_(?:128|256)|512ANDAES_(?:128|256)|1ANDAES_(?:128|256))|SHA1AND(?:RC(?:2_(?:128|40)|4_(?:128|40))|DESEDE)|MD5AND(?:TRIPLEDES|DES))|DES(?:EDE(?:WRAP)?)?|BLOWFISH|ARCFOUR|RC2"
          + "|[\\x00-\\x20]*(?:3DES|TRIPLEDES)[\\x00-\\x20]*(?:/|$)).*$";

  /** The key of the IAST settings, to load them from a config. */
  public static final ConfigGroupKey<IastConfig> IAST_CONFIG_DESC = IastConfigDescriptor.INSTANCE;

  @ConfigKey(value = "DD_IAST_ENABLED", lifecycle = BUILD_TIME, resolution = FIRST_NOT_BLANK)
  abstract String configuredEnabled();

  /**
   * Returns how IAST detects the vulnerabilities. The full detection lifts the detection limits and
   * applies more call sites.
   *
   * @return the detection mode
   */
  @ConfigKey(value = "DD_IAST_DETECTION_MODE", lifecycle = BUILD_TIME)
  public abstract IastDetectionMode detectionMode();

  /**
   * Tells whether the experimental propagation call sites are applied.
   *
   * @return whether the experimental propagation is enabled
   */
  @ConfigKey(value = "DD_IAST_EXPERIMENTAL_PROPAGATION_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean experimentalPropagationEnabled();

  /**
   * Tells whether the IAST call sites are applied to the anonymous classes.
   *
   * @return whether the anonymous classes are instrumented
   */
  @ConfigKey(value = "DD_IAST_ANONYMOUS_CLASSES_ENABLED", lifecycle = BUILD_TIME)
  public abstract boolean anonymousClassesEnabled();

  /**
   * Tells whether IAST logs its debug information.
   *
   * @return whether the debug mode is enabled
   */
  @ConfigKey("DD_IAST_DEBUG_ENABLED")
  public abstract boolean debugEnabled();

  /**
   * Returns where the tainted objects are tracked.
   *
   * @return the context mode
   */
  @ConfigKey("DD_IAST_CONTEXT_MODE")
  public abstract IastContext.Mode contextMode();

  @ConfigKey("DD_IAST_MAX_CONCURRENT_REQUESTS")
  abstract int configuredMaxConcurrentRequests();

  @ConfigKey("DD_IAST_VULNERABILITIES_PER_REQUEST")
  abstract int configuredVulnerabilitiesPerRequest();

  @ConfigKey("DD_IAST_REQUEST_SAMPLING")
  abstract float configuredRequestSampling();

  @ConfigKey("DD_IAST_DEDUPLICATION_ENABLED")
  abstract boolean configuredDeduplicationEnabled();

  @ConfigKey("DD_IAST_MAX_RANGE_COUNT")
  abstract int configuredMaxRangeCount();

  // TODO(CFG-2) Bind the list as Set<String> and drop the derived value once the configuration
  //  registry declares it as an array instead of a string: its declared default is an array.
  @ConfigKey(value = "DD_IAST_WEAK_HASH_ALGORITHMS", defaultMethod = "defaultWeakHashAlgorithms")
  abstract String configuredWeakHashAlgorithms();

  // TODO(CFG-5) Declare the default regular expression in the registry, which declares none.
  @ConfigKey(value = "DD_IAST_WEAK_CIPHER_ALGORITHMS", parser = PatternParser.class)
  @Nullable
  abstract Pattern configuredWeakCipherAlgorithms();

  /**
   * Returns the verbosity of the IAST telemetry, as set, whether telemetry is enabled or not.
   *
   * @return the verbosity
   */
  @ConfigKey("DD_IAST_TELEMETRY_VERBOSITY")
  public abstract Verbosity telemetryVerbosity();

  /**
   * Tells whether the sensitive parts of the evidences are redacted.
   *
   * @return whether the redaction is enabled
   */
  @ConfigKey("DD_IAST_REDACTION_ENABLED")
  public abstract boolean redactionEnabled();

  /**
   * Returns the regular expression of the names whose values are redacted.
   *
   * @return the regular expression
   */
  @ConfigKey("DD_IAST_REDACTION_NAME_PATTERN")
  public abstract String redactionNamePattern();

  /**
   * Returns the regular expression of the values that are redacted.
   *
   * @return the regular expression
   */
  @ConfigKey("DD_IAST_REDACTION_VALUE_PATTERN")
  public abstract String redactionValuePattern();

  /**
   * Returns the largest length of a value reported in an evidence or a source.
   *
   * @return the length, in characters
   */
  @ConfigKey("DD_IAST_TRUNCATION_MAX_VALUE_LENGTH")
  public abstract int truncationMaxValueLength();

  /**
   * Tells whether the stack trace leaks of the error pages are suppressed. {@code
   * DD_IAST_STACKTRACE_LEAK_SUPPRESS} is an alias of the key.
   *
   * @return whether the stack trace leaks are suppressed
   */
  @ConfigKey("DD_IAST_STACK_TRACE_LEAK_SUPPRESS")
  public abstract boolean stackTraceLeakSuppress();

  /**
   * Tells whether the hardcoded secrets of the loaded classes are reported.
   *
   * @return whether the hardcoded secret detection is enabled
   */
  @ConfigKey("DD_IAST_HARDCODED_SECRET_ENABLED")
  public abstract boolean hardcodedSecretEnabled();

  /**
   * Tells whether the locations of the vulnerabilities are mapped to their source files, for the
   * languages compiled to Java.
   *
   * @return whether the source mapping is enabled
   */
  @ConfigKey("DD_IAST_SOURCE_MAPPING_ENABLED")
  public abstract boolean sourceMappingEnabled();

  /**
   * Returns the largest number of classes whose source mapping is kept.
   *
   * @return the number of classes
   */
  @ConfigKey("DD_IAST_SOURCE_MAPPING_MAX_SIZE")
  public abstract int sourceMappingMaxSize();

  /**
   * Tells whether the stack traces of the vulnerabilities are reported. {@code
   * DD_IAST_STACKTRACE_ENABLED} is an alias of the key.
   *
   * @return whether the stack traces are reported
   */
  @ConfigKey("DD_IAST_STACK_TRACE_ENABLED")
  public abstract boolean stackTraceEnabled();

  /**
   * Returns the security controls that sanitize or validate the tainted values.
   *
   * @return the security controls, or {@code null} for none
   */
  @ConfigKey("DD_IAST_SECURITY_CONTROLS_CONFIGURATION")
  @Nullable
  public abstract String securityControlsConfiguration();

  /**
   * Returns the number of rows of a database result set whose values are tainted.
   *
   * @return the number of rows
   */
  @ConfigKey("DD_IAST_DB_ROWS_TO_TAINT")
  public abstract int dbRowsToTaint();

  /**
   * Returns the activation that {@code DD_IAST_ENABLED} selects.
   *
   * @return the activation
   */
  @Derived
  public ProductActivation activation() {
    return ProductActivation.fromString(configuredEnabled());
  }

  /**
   * Returns the largest number of requests analyzed at the same time.
   *
   * @return the number of requests, or {@link IastDetectionMode#UNLIMITED} for the full detection
   */
  @Derived
  public int maxConcurrentRequests() {
    return isFullDetection() ? UNLIMITED : configuredMaxConcurrentRequests();
  }

  /**
   * Returns the largest number of vulnerabilities reported for a request.
   *
   * @return the number of vulnerabilities, or {@link IastDetectionMode#UNLIMITED} for the full
   *     detection
   */
  @Derived
  public int vulnerabilitiesPerRequest() {
    return isFullDetection() ? UNLIMITED : configuredVulnerabilitiesPerRequest();
  }

  /**
   * Returns the percentage of the requests that are analyzed.
   *
   * @return the percentage, {@code 100} for the full detection
   */
  @Derived
  public float requestSampling() {
    return isFullDetection() ? 100 : configuredRequestSampling();
  }

  /**
   * Tells whether the vulnerabilities already reported are dropped.
   *
   * @return whether the deduplication is enabled, never for the full detection
   */
  @Derived
  public boolean deduplicationEnabled() {
    return !isFullDetection() && configuredDeduplicationEnabled();
  }

  /**
   * Returns the largest number of tainted ranges of a value.
   *
   * @return the number of ranges, {@link Integer#MAX_VALUE} for the full detection
   */
  @Derived
  public int maxRangeCount() {
    return isFullDetection() ? Integer.MAX_VALUE : configuredMaxRangeCount();
  }

  /**
   * Returns the hash algorithms reported as weak.
   *
   * @return the unmodifiable algorithm names
   */
  @Derived
  public Set<String> weakHashAlgorithms() {
    return unmodifiableSet(new HashSet<>(parseList(configuredWeakHashAlgorithms(), ',')));
  }

  /**
   * Returns the pattern of the cipher algorithms reported as weak.
   *
   * @return the pattern
   */
  @Derived
  public Pattern weakCipherAlgorithms() {
    Pattern pattern = configuredWeakCipherAlgorithms();
    return pattern != null ? pattern : Pattern.compile(DEFAULT_WEAK_CIPHER_ALGORITHMS);
  }

  private boolean isFullDetection() {
    return detectionMode() == IastDetectionMode.FULL;
  }

  static String defaultWeakHashAlgorithms() {
    return String.join(",", DEFAULT_WEAK_HASH_ALGORITHMS);
  }

  /** Compiles a regular expression. */
  public static final class PatternParser implements ValueParser<Pattern> {
    @Override
    public Pattern parse(String value) {
      return Pattern.compile(value);
    }
  }
}
