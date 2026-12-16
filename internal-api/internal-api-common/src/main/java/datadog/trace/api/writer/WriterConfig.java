package datadog.trace.api.writer;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import datadog.trace.api.ProtocolVersion;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The trace writer settings: the writer type, the tags it injects, the agent protocol, the
 * prioritization, and when traces are flushed, partially, periodically or while they run.
 */
@ConfigGroup
public abstract class WriterConfig {
  /** The key of the trace writer settings, to load them from a config. */
  public static final ConfigGroupKey<WriterConfig> WRITER_CONFIG_DESC =
      WriterConfigDescriptor.INSTANCE;

  private static final Logger log = LoggerFactory.getLogger(WriterConfig.class);
  private static final long DEFAULT_LONG_RUNNING_INITIAL_FLUSH_INTERVAL = 20;
  private static final long DEFAULT_LONG_RUNNING_FLUSH_INTERVAL = 120;

  /**
   * Returns the type of the trace writer, as set. {@link datadog.trace.api.Config#getWriterType()}
   * also defaults it from the OTLP exporter and applies the OpenTelemetry semantics.
   *
   * @return the writer type, or {@code null} if unset
   */
  // TODO(CFG-3) Declare no default in the registry: the writer type follows the OTLP exporter.
  //  Until then, the key defaults to unset and telemetry reports a null default.
  @ConfigKey(value = "DD_WRITER_TYPE", defaultMethod = "unsetString")
  @Nullable
  public abstract String configuredWriterType();

  /**
   * Tells whether the baggage is injected as span tags, as set. {@link
   * datadog.trace.api.Config#isInjectBaggageAsTagsEnabled()} also defaults it from the OTLP
   * exporter.
   *
   * @return whether the baggage is injected, or {@code null} if unset
   */
  // TODO(CFG-3) Declare no default in the registry: the injection is off with the OTLP exporter.
  //  Until then, the key defaults to unset and telemetry reports a null default.
  @ConfigKey(value = "DD_WRITER_BAGGAGE_INJECT", defaultMethod = "unsetBoolean")
  @Nullable
  public abstract Boolean configuredBaggageInjectEnabled();

  /**
   * Tells whether the span links are injected as span tags, as set. {@link
   * datadog.trace.api.Config#isInjectLinksAsTagsEnabled()} also defaults it from the OTLP exporter.
   *
   * @return whether the span links are injected, or {@code null} if unset
   */
  // TODO(CFG-3) Declare no default in the registry: the injection is off with the OTLP exporter.
  //  Until then, the key defaults to unset and telemetry reports a null default.
  @ConfigKey(value = "DD_WRITER_LINKS_INJECT", defaultMethod = "unsetBoolean")
  @Nullable
  public abstract Boolean configuredLinksInjectEnabled();

  @ConfigKey("DD_TRACE_AGENT_PROTOCOL_VERSION")
  abstract String configuredProtocolVersion();

  @ConfigKey("DD_TRACE_AGENT_V0_5_ENABLED")
  abstract boolean v05Enabled();

  /**
   * Returns the name of the prioritization of the traces in the writer queues, such as {@code
   * FAST_LANE} or {@code ENSURE_TRACE}.
   *
   * @return the prioritization name
   */
  @ConfigKey("DD_PRIORITIZATION_TYPE")
  public abstract String prioritizationType();

  /**
   * Tells whether the finished spans of a trace are flushed before the trace ends.
   *
   * @return whether the partial flush is enabled
   */
  @ConfigKey("DD_TRACE_PARTIAL_FLUSH_ENABLED")
  public abstract boolean partialFlushEnabled();

  @ConfigKey("DD_TRACE_PARTIAL_FLUSH_MIN_SPANS")
  abstract int configuredPartialFlushMinSpans();

  /**
   * Returns the interval of the trace flushes.
   *
   * @return the interval, in seconds
   */
  @ConfigKey("DD_TRACE_FLUSH_INTERVAL")
  public abstract float flushInterval();

  /**
   * Tells whether the running spans of long running traces are written periodically.
   *
   * @return whether the long running traces are enabled
   */
  @ConfigKey("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_ENABLED")
  public abstract boolean longRunningEnabled();

  @ConfigKey("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_INITIAL_FLUSH_INTERVAL")
  abstract long configuredLongRunningInitialFlushInterval();

  @ConfigKey("DD_TRACE_EXPERIMENTAL_LONG_RUNNING_FLUSH_INTERVAL")
  abstract long configuredLongRunningFlushInterval();

  /**
   * Returns the duration above which a local trace is kept, as set. It only applies when {@link
   * #keepLatencyThresholdEnabled()}.
   *
   * @return the threshold, in milliseconds
   */
  @ConfigKey("DD_TRACE_EXPERIMENTAL_KEEP_LATENCY_THRESHOLD_MS")
  public abstract int keepLatencyThresholdMs();

  /**
   * Returns the maximum duration of the post-processing of a trace.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_TRACE_POST_PROCESSING_TIMEOUT")
  public abstract long postProcessingTimeout();

  /**
   * Tells whether a trace is written only once all its spans are finished and its continuations
   * resolved.
   *
   * @return whether the strict writes are enabled
   */
  @ConfigKey("DD_TRACE_STRICT_WRITES_ENABLED")
  public abstract boolean strictWritesEnabled();

  /**
   * Tells whether the hostname is reported with the traces.
   *
   * @return whether the hostname is reported
   */
  @ConfigKey("DD_TRACE_REPORT_HOSTNAME")
  public abstract boolean reportHostName();

  /**
   * Returns the version of the protocol of the traces sent to the agent. Version {@code 0.5} is
   * also picked by {@code DD_TRACE_AGENT_V0_5_ENABLED}, unless version {@code 1.0} is set.
   *
   * @return the protocol version, {@code 0.4} if unknown
   */
  @Derived
  public ProtocolVersion protocolVersion() {
    ProtocolVersion protocol = ProtocolVersion.fromConfigValue(configuredProtocolVersion());
    if (protocol != ProtocolVersion.V1_0 && v05Enabled()) {
      return ProtocolVersion.V0_5;
    }
    return protocol;
  }

  /**
   * Returns the minimum number of finished spans of a trace to flush them before the trace ends.
   *
   * @return the number of spans, or {@code 0} if the partial flush is disabled
   */
  @Derived
  public int partialFlushMinSpans() {
    return partialFlushEnabled() ? configuredPartialFlushMinSpans() : 0;
  }

  /**
   * Tells whether the local traces longer than {@link #keepLatencyThresholdMs()} are kept. It
   * requires a positive threshold and the partial flush disabled, so that the traces are complete.
   *
   * @return whether the latency threshold applies
   */
  @Derived
  public boolean keepLatencyThresholdEnabled() {
    return !partialFlushEnabled() && keepLatencyThresholdMs() > 0;
  }

  /**
   * Returns the delay before the first write of the running spans of a long running trace. An
   * interval outside {@code [10, 450]} logs a warning when the long running traces are enabled.
   *
   * @return the configured interval, in seconds, or {@code 20} if it is out of range
   */
  @Derived
  public long longRunningInitialFlushInterval() {
    long interval = configuredLongRunningInitialFlushInterval();
    if (longRunningEnabled() && (interval < 10 || interval > 450)) {
      log.warn(
          "Provided long running trace initial flush interval of {} seconds. It should be between 10 seconds and 7.5 minutes."
              + "Setting the flush interval to the default value of {} seconds .",
          interval,
          DEFAULT_LONG_RUNNING_INITIAL_FLUSH_INTERVAL);
      return DEFAULT_LONG_RUNNING_INITIAL_FLUSH_INTERVAL;
    }
    return interval;
  }

  /**
   * Returns the interval of the writes of the running spans of a long running trace. An interval
   * outside {@code [20, 450]} logs a warning when the long running traces are enabled.
   *
   * @return the configured interval, in seconds, or {@code 120} if it is out of range
   */
  @Derived
  public long longRunningFlushInterval() {
    long interval = configuredLongRunningFlushInterval();
    if (longRunningEnabled() && (interval < 20 || interval > 450)) {
      log.warn(
          "Provided long running trace flush interval of {} seconds. It should be between 20 seconds and 7.5 minutes."
              + "Setting the flush interval to the default value of {} seconds .",
          interval,
          DEFAULT_LONG_RUNNING_FLUSH_INTERVAL);
      return DEFAULT_LONG_RUNNING_FLUSH_INTERVAL;
    }
    return interval;
  }

  @Nullable
  static String unsetString() {
    return null;
  }

  @Nullable
  static Boolean unsetBoolean() {
    return null;
  }
}
