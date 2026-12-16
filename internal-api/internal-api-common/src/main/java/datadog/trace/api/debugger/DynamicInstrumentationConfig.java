package datadog.trace.api.debugger;

import static datadog.config.internal.ValueParsing.parseList;
import static java.util.Collections.unmodifiableSet;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.config.ValueParser;
import java.util.LinkedHashSet;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The Dynamic Instrumentation settings: the product switch, the probe sources, the uploads of the
 * snapshots and diagnostics, the capture limits, the redaction and the source file tracking.
 */
@ConfigGroup
public abstract class DynamicInstrumentationConfig {
  /** The key of the Dynamic Instrumentation settings, to load them from a config. */
  public static final ConfigGroupKey<DynamicInstrumentationConfig>
      DYNAMIC_INSTRUMENTATION_CONFIG_DESC = DynamicInstrumentationConfigDescriptor.INSTANCE;

  /**
   * Returns the product switch. Remote Configuration can also start and stop the product.
   *
   * @return whether Dynamic Instrumentation is enabled at startup
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_ENABLED")
  public abstract boolean enabled();

  /**
   * Returns the URL the snapshots are sent to when the Agent offers no debugger endpoint.
   *
   * @return the URL, or {@code null} to build it from the Agent URL
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_SNAPSHOT_URL")
  @Nullable
  public abstract String snapshotUrl();

  /**
   * Returns the file the probe definitions are loaded from, instead of Remote Configuration.
   *
   * @return the file path, or {@code null} for none
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_PROBE_FILE")
  @Nullable
  public abstract String probeFile();

  /**
   * Returns the timeout of an upload request.
   *
   * @return the timeout, in seconds
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_UPLOAD_TIMEOUT")
  public abstract int uploadTimeout();

  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_UPLOAD_FLUSH_INTERVAL")
  abstract int configuredUploadFlushInterval();

  // TODO(CFG-4) Declare a decimal type in the registry, then drop the parser.
  @ConfigKey(
      value = "DD_DYNAMIC_INSTRUMENTATION_UPLOAD_INTERVAL_SECONDS",
      parser = FloatParser.class)
  @Nullable
  abstract Float configuredUploadIntervalSeconds();

  /**
   * Returns the largest number of snapshots or diagnostics in an upload.
   *
   * @return the batch size
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_UPLOAD_BATCH_SIZE")
  public abstract int uploadBatchSize();

  /**
   * Returns the largest size of a probe definitions payload.
   *
   * @return the size, in KiB
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_MAX_PAYLOAD_SIZE")
  public abstract int maxPayloadSize();

  /**
   * Tells whether the probe metrics are sent. They also need the runtime metrics to be enabled.
   *
   * @return whether the metrics are enabled
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_METRICS_ENABLED")
  public abstract boolean metricsEnabled();

  /**
   * Tells whether the instrumented class files are dumped to disk.
   *
   * @return whether the class files are dumped
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_CLASSFILE_DUMP_ENABLED")
  public abstract boolean classFileDumpEnabled();

  /**
   * Returns the interval between two polls of the probe definitions.
   *
   * @return the interval, in seconds
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_POLL_INTERVAL")
  public abstract int pollInterval();

  /**
   * Returns the interval between two emissions of the probe statuses.
   *
   * @return the interval, in seconds
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_DIAGNOSTICS_INTERVAL")
  public abstract int diagnosticsInterval();

  /**
   * Tells whether the instrumented bytecode is verified.
   *
   * @return whether the bytecode is verified
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_VERIFY_BYTECODE")
  public abstract boolean verifyByteCode();

  /**
   * Returns the probe type to instrument every method with, for testing.
   *
   * @return the probe type, or {@code null} for none
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_INSTRUMENT_THE_WORLD")
  @Nullable
  public abstract String instrumentTheWorld();

  /**
   * Returns the file of the classes the instrument-the-world mode skips.
   *
   * @return the file path, or {@code null} for none
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_EXCLUDE_FILES")
  @Nullable
  public abstract String excludeFiles();

  /**
   * Returns the file of the classes the instrument-the-world mode is limited to.
   *
   * @return the file path, or {@code null} for none
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_INCLUDE_FILES")
  @Nullable
  public abstract String includeFiles();

  /**
   * Returns how the capture timeouts are measured.
   *
   * @return {@code CPU} for the thread CPU time, {@code WALL-PAUSE-DETECTOR} for the wall clock
   *     time without the JVM pauses, else the wall clock time
   */
  @ConfigKey("DD_INTERNAL_DYNAMIC_INSTRUMENTATION_TIMEOUT_CHECKER_MODE")
  public abstract String timeoutCheckerMode();

  /**
   * Returns the time limit of a snapshot capture. {@code
   * DD_DYNAMIC_INSTRUMENTATION_CAPTURE_TIMEOUT} is an alias of the key.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_CAPTURE_TIMEOUT_MS")
  public abstract int captureTimeout();

  /**
   * Returns the time limit of a probe expression evaluation.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_EVALUATION_TIMEOUT_MS")
  public abstract int evalTimeout();

  /**
   * Returns the identifiers redacted in addition to the predefined ones.
   *
   * @return the comma-separated identifiers, empty for none
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_REDACTED_IDENTIFIERS")
  public abstract String redactedIdentifiers();

  // TODO(CFG-2) Bind the list as Set<String> and drop the derived value once the configuration
  //  registry declares it as an array instead of a string.
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_REDACTION_EXCLUDED_IDENTIFIERS")
  @Nullable
  abstract String configuredRedactionExcludedIdentifiers();

  /**
   * Returns the types whose values are redacted.
   *
   * @return the comma-separated class names or package patterns, empty for none
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_REDACTED_TYPES")
  public abstract String redactedTypes();

  /**
   * Returns how much the local variables are hoisted to be captured at method exit.
   *
   * @return the hoisting level, {@code 0} for none
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_LOCALVAR_HOISTING_LEVEL")
  public abstract int localVarHoistingLevel();

  /**
   * Tells whether the loaded classes are tracked by source file, to retransform them all when a
   * probe targets a source file.
   *
   * @return whether the source files are tracked
   */
  @ConfigKey("DD_DYNAMIC_INSTRUMENTATION_SOURCE_FILE_TRACKING_ENABLED")
  public abstract boolean sourceFileTrackingEnabled();

  /**
   * Tells whether the source files are tracked when the classes load rather than in the background.
   *
   * @return whether the source files are tracked synchronously
   */
  @ConfigKey("DD_INTERNAL_DYNAMIC_INSTRUMENTATION_SYNCHRONOUS_SOURCE_FILE_TRACKING_ENABLED")
  public abstract boolean synchronousSourceFileTrackingEnabled();

  /**
   * Returns the interval between two uploads of the snapshots, from {@code
   * DD_DYNAMIC_INSTRUMENTATION_UPLOAD_INTERVAL_SECONDS} if set, else from {@code
   * DD_DYNAMIC_INSTRUMENTATION_UPLOAD_FLUSH_INTERVAL}.
   *
   * @return the interval, in milliseconds, {@code 0} to adapt it to the load
   */
  @Derived
  public int uploadFlushInterval() {
    Float seconds = configuredUploadIntervalSeconds();
    return seconds != null ? (int) (seconds * 1000) : configuredUploadFlushInterval();
  }

  /**
   * Returns the largest size of a probe definitions payload.
   *
   * @return the size, in bytes
   */
  @Derived
  public long maxPayloadSizeBytes() {
    return maxPayloadSize() * 1024L;
  }

  /**
   * Returns the predefined identifiers that are not redacted.
   *
   * @return the unmodifiable identifiers, none if unset
   */
  @Derived
  public Set<String> redactionExcludedIdentifiers() {
    return unmodifiableSet(
        new LinkedHashSet<>(parseList(configuredRedactionExcludedIdentifiers(), ',')));
  }

  /** Parses a decimal declared as a string. */
  public static final class FloatParser implements ValueParser<Float> {
    @Override
    public Float parse(String value) {
      return Float.valueOf(value.trim());
    }
  }
}
