package datadog.trace.bootstrap.config.provider;

import static datadog.trace.api.ConfigDefaults.DEFAULT_LOGS_OTEL_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_METRICS_OTEL_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_OTEL_ENABLED;
import static datadog.trace.api.config.GeneralConfig.ENV;
import static datadog.trace.api.config.GeneralConfig.LOG_LEVEL;
import static datadog.trace.api.config.GeneralConfig.RUNTIME_METRICS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.SERVICE_NAME;
import static datadog.trace.api.config.GeneralConfig.TAGS;
import static datadog.trace.api.config.GeneralConfig.VERSION;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_BATCH_SIZE;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_EXPORTER;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_INTERVAL;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_QUEUE_SIZE;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_CARDINALITY_LIMIT;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_EXPERIMENTAL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_EXPORTER;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_INTERVAL;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.OTEL_TRACES_SPAN_METRICS_ENABLED;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_COMPRESSION;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_ENDPOINT;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_HEADERS;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.OTLP_LOGS_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_COMPRESSION;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_ENDPOINT;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_HEADERS;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TEMPORALITY_PREFERENCE;
import static datadog.trace.api.config.OtlpConfig.OTLP_METRICS_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_COMPRESSION;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_ENDPOINT;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_HEADERS;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_PROTOCOL;
import static datadog.trace.api.config.OtlpConfig.OTLP_TRACES_TIMEOUT;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_EXPORTER;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_EXTENSIONS_PATH;
import static datadog.trace.api.config.TracerConfig.REQUEST_HEADER_TAGS;
import static datadog.trace.api.config.TracerConfig.RESPONSE_HEADER_TAGS;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.api.config.TracerConfig.TRACE_SAMPLE_RATE;
import static datadog.trace.util.ConfigStrings.toEnvVar;
import static datadog.trace.util.ConfigStrings.toEnvVarLowerCase;
import static java.util.Collections.unmodifiableMap;

import datadog.config.ConfigOrigin;
import datadog.config.internal.ValueParsing;
import datadog.environment.SystemProperties;
import datadog.trace.api.TracePropagationStyle;
import datadog.trace.api.telemetry.OtelEnvMetricCollectorProvider;
import datadog.trace.config.inversion.ConfigHelper;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Maps OpenTelemetry system properties and environment variables to their Datadog equivalents. */
final class OtelEnvironmentConfigSource extends ConfigProvider.Source {
  private static final Logger log = LoggerFactory.getLogger(OtelEnvironmentConfigSource.class);

  /** Whether problems with the OpenTelemetry settings are logged and counted in telemetry. */
  private final boolean reportProblems;

  private final boolean enabled;

  private final boolean sdkDisabled;

  private final Map<String, String> otelEnvironment = new HashMap<>();

  private final Properties otelConfigFile;

  private final Properties datadogConfigFile;

  @Override
  protected String get(String key) {
    String value = otelEnvironment.get(key);
    if (null == value && enabled && key.startsWith("otel.")) {
      value = getOtelProperty(key);
    }
    return value;
  }

  @Override
  public ConfigOrigin origin() {
    return ConfigOrigin.ENV;
  }

  OtelEnvironmentConfigSource() {
    this(null);
  }

  OtelEnvironmentConfigSource(Properties datadogConfigFile) {
    this(datadogConfigFile, true);
  }

  /**
   * Maps the OpenTelemetry settings.
   *
   * @param datadogConfigFile the Datadog properties file, or {@code null} if there is none
   * @param reportProblems whether problems with the OpenTelemetry settings are logged and counted
   *     in telemetry
   */
  OtelEnvironmentConfigSource(Properties datadogConfigFile, boolean reportProblems) {
    this.reportProblems = reportProblems;
    this.otelConfigFile = loadOtelConfigFile();
    this.datadogConfigFile = datadogConfigFile;
    // OTEL_SDK_DISABLED applies even when no OpenTelemetry signal is enabled
    this.sdkDisabled = "true".equalsIgnoreCase(getOtelProperty("otel.sdk.disabled"));
    this.enabled =
        !sdkDisabled && (traceOtelEnabled() || metricsOtelEnabled() || logsOtelEnabled());

    if (sdkDisabled) {
      // DD_TRACE_ENABLED can turn tracing back on, unlike the other switches, which
      // InstrumenterConfig and Config enforce. Other OpenTelemetry settings are ignored.
      capture(TRACE_ENABLED, "false");
      capture(TRACE_OTEL_ENABLED, "false");
      capture(METRICS_OTEL_ENABLED, "false");
      capture(LOGS_OTEL_ENABLED, "false");
      capture(RUNTIME_METRICS_ENABLED, "false");
    } else if (enabled) {
      setupOtelEnvironment();
    }
  }

  /**
   * Returns {@code true} when {@code OTEL_SDK_DISABLED=true}, which also turns off OpenTelemetry
   * signals and runtime metrics whatever their Datadog settings.
   */
  boolean isSdkDisabled() {
    return sdkDisabled;
  }

  /**
   * Returns the Datadog settings mapped from the OpenTelemetry ones when this source was created.
   *
   * @return the unmodifiable settings, keyed by Datadog property name such as {@code service}
   */
  Map<String, String> getDatadogSettings() {
    return unmodifiableMap(otelEnvironment);
  }

  private void setupOtelEnvironment() {
    // Reports that DD_TRACE_OTEL_ENABLED hides OTEL_SDK_DISABLED, which only applies when true
    getOtelProperty("otel.sdk.disabled", "dd." + TRACE_OTEL_ENABLED);

    String logLevel = getOtelProperty("otel.log.level", "dd." + LOG_LEVEL);
    String resourceAttributes = getOtelProperty("otel.resource.attributes", "dd." + TAGS);
    String serviceName = getOtelProperty("otel.service.name", "dd." + SERVICE_NAME);
    if (null != resourceAttributes) {
      Map<String, String> attributeMap = parseOtelMap(resourceAttributes);
      capture(SERVICE_NAME, attributeMap.remove("service.name"));
      capture(VERSION, attributeMap.remove("service.version"));
      String environment = attributeMap.remove("deployment.environment");
      String namedEnvironment = attributeMap.remove("deployment.environment.name");
      capture(ENV, namedEnvironment != null ? namedEnvironment : environment);
      capture(TAGS, renderDatadogMap(attributeMap));
    }
    capture(LOG_LEVEL, logLevel);
    capture(SERVICE_NAME, serviceName);

    if (traceOtelEnabled()) {
      setupTraceOtelEnvironment();
    }

    if (metricsOtelEnabled()) {
      setupMetricsOtelEnvironment();
    } else {
      capture(RUNTIME_METRICS_ENABLED, selectExporter("metrics") == Exporter.NONE ? "false" : null);
    }

    if (logsOtelEnabled()) {
      setupLogsOtelEnvironment();
    } else {
      selectExporter("logs"); // only to warn about unsupported values
    }
  }

  private void setupTraceOtelEnvironment() {
    String propagators = getOtelProperty("otel.propagators", "dd." + TRACE_PROPAGATION_STYLE);
    String tracesSampler = getOtelProperty("otel.traces.sampler", "dd." + TRACE_SAMPLE_RATE);
    String requestHeaders = getOtelHeaders("request-headers", "dd." + REQUEST_HEADER_TAGS);
    String responseHeaders = getOtelHeaders("response-headers", "dd." + RESPONSE_HEADER_TAGS);
    String extensions = getOtelProperty("otel.javaagent.extensions", "dd." + TRACE_EXTENSIONS_PATH);
    capture(TRACE_PROPAGATION_STYLE, mapPropagationStyle(propagators));
    capture(TRACE_SAMPLE_RATE, mapSampleRate(tracesSampler));
    capture(REQUEST_HEADER_TAGS, mapHeaderTags("http.request.header.", requestHeaders));
    capture(RESPONSE_HEADER_TAGS, mapHeaderTags("http.response.header.", responseHeaders));
    capture(TRACE_EXTENSIONS_PATH, extensions);
    capture(
        OTEL_TRACES_SPAN_METRICS_ENABLED,
        getOtelProperty(
            "otel.traces.span.metrics.enabled", "dd." + OTEL_TRACES_SPAN_METRICS_ENABLED));

    switch (selectExporter("traces")) {
      case OTLP: // traces defaults to non-OTLP (i.e. datadog)
        capture(TRACE_OTEL_EXPORTER, "otlp");
        capture(
            OTLP_TRACES_HEADERS,
            getOtelOtlpProperty("traces", "headers", "dd." + OTLP_TRACES_HEADERS));
        capture(
            OTLP_TRACES_PROTOCOL,
            getOtelOtlpProperty("traces", "protocol", "dd." + OTLP_TRACES_PROTOCOL));
        capture(
            OTLP_TRACES_COMPRESSION,
            getOtelOtlpProperty("traces", "compression", "dd." + OTLP_TRACES_COMPRESSION));
        capture(
            OTLP_TRACES_TIMEOUT,
            getOtelOtlpProperty("traces", "timeout", "dd." + OTLP_TRACES_TIMEOUT));
        capture(
            OTLP_TRACES_ENDPOINT,
            getOtelOtlpProperty("traces", "endpoint", "dd." + OTLP_TRACES_ENDPOINT));
        break;
      case NONE:
        capture(TRACE_ENABLED, "false");
        break;
      default:
        break;
    }
  }

  private void setupMetricsOtelEnvironment() {
    capture(
        METRICS_OTEL_INTERVAL,
        getOtelProperty("otel.metric.export.interval", "dd." + METRICS_OTEL_INTERVAL));
    capture(
        METRICS_OTEL_TIMEOUT,
        getOtelProperty("otel.metric.export.timeout", "dd." + METRICS_OTEL_TIMEOUT));
    capture(
        METRICS_OTEL_CARDINALITY_LIMIT,
        getOtelProperty(
            "otel.java.metrics.cardinality.limit", "dd." + METRICS_OTEL_CARDINALITY_LIMIT));
    capture(
        METRICS_OTEL_EXPERIMENTAL_ENABLED,
        getOtelProperty(
            "otel.instrumentation.runtime-telemetry.emit-experimental-metrics",
            "dd." + METRICS_OTEL_EXPERIMENTAL_ENABLED));

    switch (selectExporter("metrics")) {
      case UNSET: // metrics defaults to OTLP
      case OTLP:
        capture(METRICS_OTEL_EXPORTER, "otlp");
        capture(
            OTLP_METRICS_HEADERS,
            getOtelOtlpProperty("metrics", "headers", "dd." + OTLP_METRICS_HEADERS));
        capture(
            OTLP_METRICS_PROTOCOL,
            getOtelOtlpProperty("metrics", "protocol", "dd." + OTLP_METRICS_PROTOCOL));
        capture(
            OTLP_METRICS_COMPRESSION,
            getOtelOtlpProperty("metrics", "compression", "dd." + OTLP_METRICS_COMPRESSION));
        capture(
            OTLP_METRICS_TIMEOUT,
            getOtelOtlpProperty("metrics", "timeout", "dd." + OTLP_METRICS_TIMEOUT));
        capture(
            OTLP_METRICS_ENDPOINT,
            getOtelOtlpProperty("metrics", "endpoint", "dd." + OTLP_METRICS_ENDPOINT));
        capture(
            OTLP_METRICS_TEMPORALITY_PREFERENCE,
            getOtelProperty(
                "otel.exporter.otlp.metrics.temporality.preference",
                "dd." + OTLP_METRICS_TEMPORALITY_PREFERENCE));
        break;
      case NONE:
        capture(RUNTIME_METRICS_ENABLED, "false");
        break;
      default:
        break;
    }
  }

  private void setupLogsOtelEnvironment() {
    capture(
        LOGS_OTEL_INTERVAL,
        getOtelProperty("otel.blrp.schedule.delay", "dd." + LOGS_OTEL_INTERVAL));
    capture(
        LOGS_OTEL_TIMEOUT, getOtelProperty("otel.blrp.export.timeout", "dd." + LOGS_OTEL_TIMEOUT));
    capture(
        LOGS_OTEL_QUEUE_SIZE,
        getOtelProperty("otel.blrp.max.queue.size", "dd." + LOGS_OTEL_QUEUE_SIZE));
    capture(
        LOGS_OTEL_BATCH_SIZE,
        getOtelProperty("otel.blrp.max.export.batch.size", "dd." + LOGS_OTEL_BATCH_SIZE));
    switch (selectExporter("logs")) {
      case UNSET: // logs defaults to OTLP
      case OTLP:
        capture(LOGS_OTEL_EXPORTER, "otlp");
        capture(
            OTLP_LOGS_HEADERS, getOtelOtlpProperty("logs", "headers", "dd." + OTLP_LOGS_HEADERS));
        capture(
            OTLP_LOGS_PROTOCOL,
            getOtelOtlpProperty("logs", "protocol", "dd." + OTLP_LOGS_PROTOCOL));
        capture(
            OTLP_LOGS_COMPRESSION,
            getOtelOtlpProperty("logs", "compression", "dd." + OTLP_LOGS_COMPRESSION));
        capture(
            OTLP_LOGS_TIMEOUT, getOtelOtlpProperty("logs", "timeout", "dd." + OTLP_LOGS_TIMEOUT));
        capture(
            OTLP_LOGS_ENDPOINT,
            getOtelOtlpProperty("logs", "endpoint", "dd." + OTLP_LOGS_ENDPOINT));
        break;
      default:
        break;
    }
  }

  private boolean traceOtelEnabled() {
    return datadogBoolean("dd." + TRACE_OTEL_ENABLED, DEFAULT_TRACE_OTEL_ENABLED);
  }

  private boolean metricsOtelEnabled() {
    return datadogBoolean("dd." + METRICS_OTEL_ENABLED, DEFAULT_METRICS_OTEL_ENABLED);
  }

  private boolean logsOtelEnabled() {
    return datadogBoolean("dd." + LOGS_OTEL_ENABLED, DEFAULT_LOGS_OTEL_ENABLED);
  }

  /**
   * Gets a Datadog boolean property as the config groups resolve it: invalid values are skipped, so
   * the next source, then the default, applies.
   *
   * @param sysProp the system property name
   * @param defaultValue the value when no source sets a valid one
   * @return the resolved value
   */
  private boolean datadogBoolean(String sysProp, boolean defaultValue) {
    // Always validate through ConfigHelper so STRICT_TEST mode can detect unsupported configs
    String envValue = ConfigHelper.env(toEnvVar(sysProp));
    Boolean value = parsedBoolean(SystemProperties.get(sysProp));
    if (value == null) {
      value = parsedBoolean(envValue);
    }
    if (value == null && null != datadogConfigFile) {
      value = parsedBoolean(datadogConfigFile.getProperty(sysProp));
    }
    return value != null ? value : defaultValue;
  }

  @Nullable
  private static Boolean parsedBoolean(@Nullable String value) {
    if (value == null) {
      return null;
    }
    try {
      return ValueParsing.parseBoolean(value.trim());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /**
   * Gets an OpenTelemetry property.
   *
   * <p>Checks system properties, environment variables, and the optional OpenTelemetry config file.
   * If the equivalent Datadog property is also set then log a warning and return {@code null}.
   */
  private String getOtelProperty(String otelSysProp, String ddSysProp) {
    String otelValue = getOtelProperty(otelSysProp);
    if (null == otelValue) {
      return null;
    }
    String ddValue = getDatadogProperty(ddSysProp);
    if (null != ddValue) {
      reportHidden(otelSysProp, ddSysProp);
      return null;
    }
    return otelValue;
  }

  /**
   * Gets an OpenTelemetry property.
   *
   * <p>Checks system properties, environment variables, and the optional OpenTelemetry config file.
   * Empty values are treated as unset, as required by the OpenTelemetry specification.
   */
  private String getOtelProperty(String sysProp) {
    String value = getProperty(sysProp);
    if (isEmpty(value) && null != otelConfigFile) {
      value = otelConfigFile.getProperty(sysProp);
    }
    return isEmpty(value) ? null : value;
  }

  private static boolean isEmpty(String value) {
    return null == value || value.isEmpty();
  }

  /**
   * Gets an OpenTelemetry OTLP property, checking the signal specific key before the general one.
   *
   * <p>Checks system properties, environment variables, and the optional OpenTelemetry config file.
   * If the equivalent Datadog property is also set then log a warning and return {@code null}.
   */
  private String getOtelOtlpProperty(String signal, String subkey, String ddSysProp) {
    String otelKey = "otel.exporter.otlp." + signal + "." + subkey;
    String otelValue = getOtelProperty(otelKey);
    if (null == otelValue) {
      // fall back to general configuration
      otelKey = "otel.exporter.otlp." + subkey;
      otelValue = getOtelProperty(otelKey);
      // special case when using general endpoint as fallback: append appropriate suffix
      if ("endpoint".equals(subkey) && otelValue != null && !otelValue.startsWith("unix://")) {
        if ("logs".equals(signal)
            && !"grpc".equalsIgnoreCase(otelEnvironment.get(OTLP_LOGS_PROTOCOL))) {
          otelValue = otelValue + (otelValue.endsWith("/") ? "v1/logs" : "/v1/logs");
        }
        if ("metrics".equals(signal)
            && !"grpc".equalsIgnoreCase(otelEnvironment.get(OTLP_METRICS_PROTOCOL))) {
          otelValue = otelValue + (otelValue.endsWith("/") ? "v1/metrics" : "/v1/metrics");
        }
        if ("traces".equals(signal)
            && !"grpc".equalsIgnoreCase(otelEnvironment.get(OTLP_TRACES_PROTOCOL))) {
          otelValue = otelValue + (otelValue.endsWith("/") ? "v1/traces" : "/v1/traces");
        }
      }
    }
    if (null == otelValue) {
      return null;
    }
    String ddValue = getDatadogProperty(ddSysProp);
    if (null != ddValue) {
      reportHidden(otelKey, ddSysProp);
      return null;
    }
    return otelValue;
  }

  /**
   * Gets a Datadog property.
   *
   * <p>Checks system properties, environment variables, and the optional Datadog config file.
   */
  private String getDatadogProperty(String sysProp) {
    String value = getProperty(sysProp);
    if (null == value && null != datadogConfigFile) {
      value = datadogConfigFile.getProperty(sysProp);
    }
    return value;
  }

  /**
   * Gets a general property.
   *
   * <p>Checks system properties and environment variables.
   */
  private static String getProperty(String sysProp) {
    // Always validate through ConfigHelper so STRICT_TEST mode can detect unsupported configs
    String value = ConfigHelper.env(toEnvVar(sysProp));
    // System property takes precedence over environment variable
    String sysPropValue = SystemProperties.get(sysProp);
    if (sysPropValue != null) {
      value = sysPropValue;
    }
    return value;
  }

  /** Logs a problem with the OpenTelemetry settings, if this source reports them. */
  private void warn(String format, Object... arguments) {
    if (this.reportProblems) {
      log.warn(format, arguments);
    }
  }

  /**
   * Logs and counts in telemetry an OpenTelemetry setting that its Datadog equivalent hides, if
   * this source reports problems.
   */
  private void reportHidden(String otelSysProp, String ddSysProp) {
    if (this.reportProblems) {
      String otelEnvVar = toEnvVar(otelSysProp);
      log.warn("Both {} and {} are set, ignoring {}", toEnvVar(ddSysProp), otelEnvVar, otelEnvVar);
      OtelEnvMetricCollectorProvider.get()
          .setHidingOtelEnvVarMetric(toEnvVarLowerCase(otelSysProp), toEnvVarLowerCase(ddSysProp));
    }
  }

  /**
   * Logs and counts in telemetry an OpenTelemetry value that is not supported, if this source
   * reports problems.
   */
  private void reportInvalid(String otelSysProp, String ddSysProp, String value) {
    if (this.reportProblems) {
      log.warn("{}={} is not supported", toEnvVar(otelSysProp), value);
      OtelEnvMetricCollectorProvider.get()
          .setInvalidOtelEnvVarMetric(toEnvVarLowerCase(otelSysProp), toEnvVarLowerCase(ddSysProp));
    }
  }

  /** Captures a mapped OpenTelemetry property. */
  private void capture(String key, String value) {
    if (null != value) {
      otelEnvironment.put(key, value);
    }
  }

  /** Loads the optional OpenTelemetry configuration file. */
  private Properties loadOtelConfigFile() {
    String path = getProperty("otel.javaagent.configuration-file");
    if (null != path && !path.isEmpty()) {
      // Inflate '~' prefix as home folder
      String home;
      if (path.charAt(0) == '~' && (home = SystemProperties.get("user.home")) != null) {
        path = home + path.substring(1);
      }
      File file = new File(path);
      if (file.exists()) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
          Properties properties = new Properties();
          properties.load(in);
          return properties;
        } catch (Throwable e) {
          warn("Problem reading OTEL_JAVAAGENT_CONFIGURATION_FILE {} - {}", path, e.toString());
        }
      }
    }
    return null;
  }

  /** Parses a comma-separated list of items. */
  private static List<String> parseOtelList(String value) {
    List<String> list = new ArrayList<>();
    int start = 0;
    while (start < value.length()) {
      int end = value.indexOf(',', start);
      if (end < 0) {
        end = value.length();
      }
      if (end > start) {
        list.add(value.substring(start, end));
      }
      start = end + 1;
    }
    return list;
  }

  /** Parses a comma-separated list of key=value entries. */
  private static Map<String, String> parseOtelMap(String value) {
    Map<String, String> map = new LinkedHashMap<>();
    int start = 0;
    while (start < value.length()) {
      int end = value.indexOf(',', start);
      if (end < 0) {
        end = value.length();
      }
      if (end > start) {
        String entry = value.substring(start, end);
        int eq = entry.indexOf('=');
        if (eq > 0) {
          map.put(entry.substring(0, eq), entry.substring(eq + 1));
        }
      }
      start = end + 1;
    }
    return map;
  }

  /** Renders the map as a comma-separated list of key:value entries. */
  private static String renderDatadogMap(Map<String, String> map) {
    StringBuilder buf = new StringBuilder();

    for (Map.Entry<String, String> entry : map.entrySet()) {
      buf.append(entry.getKey()).append(':').append(entry.getValue()).append(',');
    }

    // remove trailing comma, mapping empty conversion to null
    return buf.length() > 1 ? buf.substring(0, buf.length() - 1) : null;
  }

  /** Maps OpenTelemetry propagators to a list of accepted propagation styles. */
  private String mapPropagationStyle(String propagators) {
    if (null == propagators) {
      return null;
    }

    StringBuilder buf = new StringBuilder();
    for (String style : parseOtelList(propagators)) {
      if ("b3".equalsIgnoreCase(style)) {
        buf.append("b3single,"); // force use of OpenTelemetry alias
      } else {
        try {
          buf.append(TracePropagationStyle.valueOfDisplayName(style)).append(',');
        } catch (IllegalArgumentException e) {
          reportInvalid("otel.propagators", "dd." + TRACE_PROPAGATION_STYLE, style);
        }
      }
    }

    // remove trailing comma, mapping empty conversion to null
    return buf.length() > 1 ? buf.substring(0, buf.length() - 1) : null;
  }

  /** Maps known OpenTelemetry samplers to a trace sample rate. */
  private String mapSampleRate(String tracesSampler) {
    if (null == tracesSampler) {
      return null;
    }

    if ("traceidratio".equalsIgnoreCase(tracesSampler)
        || "always_on".equalsIgnoreCase(tracesSampler)
        || "always_off".equalsIgnoreCase(tracesSampler)) {
      warn(
          "OTEL_TRACES_SAMPLER changed from {} to parentbased_{}; only parent based sampling is supported.",
          tracesSampler,
          tracesSampler);
      tracesSampler = "parentbased_" + tracesSampler;
    }

    if ("parentbased_traceidratio".equalsIgnoreCase(tracesSampler)) {
      return getOtelProperty("otel.traces.sampler.arg");
    } else if ("parentbased_always_on".equalsIgnoreCase(tracesSampler)) {
      return "1.0";
    } else if ("parentbased_always_off".equalsIgnoreCase(tracesSampler)) {
      return "0.0";
    }

    reportInvalid("otel.traces.sampler", "dd." + TRACE_SAMPLE_RATE, tracesSampler);
    return null;
  }

  /**
   * Selects the exporter from an OpenTelemetry exporter list, warning about each ignored entry.
   *
   * <p>Blank and unsupported entries are skipped, so a list without any supported exporter is
   * treated as unset.
   */
  private Exporter selectExporter(String signal) {
    String sysProp = "otel." + signal + ".exporter";
    String value = getOtelProperty(sysProp);
    if (null == value) {
      return Exporter.UNSET;
    }

    String envVar = toEnvVar(sysProp);
    Exporter selected = Exporter.UNSET;
    List<String> selectedNames = new ArrayList<>(); // entries mapping to the current selection
    boolean anyIgnored = false;
    for (String entry : parseOtelList(value)) {
      String name = entry.trim();
      if (name.isEmpty()) {
        continue;
      }
      Exporter exporter = parseExporter(name);
      if (exporter == Exporter.UNSUPPORTED) {
        warn("{}={} is not supported", envVar, name);
        anyIgnored = true;
      } else if (exporter.compareTo(selected) > 0) {
        // a higher precedence entry replaces the entries selected so far
        for (String ignored : selectedNames) {
          warnIgnored(envVar, ignored, exporter);
        }
        anyIgnored |= !selectedNames.isEmpty();
        selectedNames.clear();
        selectedNames.add(name);
        selected = exporter;
      } else if (exporter == selected) {
        selectedNames.add(name);
      } else {
        warnIgnored(envVar, name, selected);
        anyIgnored = true;
      }
    }
    if (anyIgnored && this.reportProblems) {
      OtelEnvMetricCollectorProvider.get()
          .setUnsupportedOtelEnvVarMetric(toEnvVarLowerCase(sysProp));
    }
    return selected;
  }

  private void warnIgnored(String envVar, String name, Exporter selected) {
    warn(
        "{}: ignoring {} combined with {}", envVar, name, selected.name().toLowerCase(Locale.ROOT));
  }

  private static Exporter parseExporter(String name) {
    if ("otlp".equalsIgnoreCase(name)) {
      return Exporter.OTLP;
    }
    if ("none".equalsIgnoreCase(name)) {
      return Exporter.NONE;
    }
    return Exporter.UNSUPPORTED;
  }

  /**
   * Exporter selection outcomes, in increasing order of precedence.
   *
   * <p>When a list holds several exporters, the highest declared one wins. This single-winner
   * resolution only works because the tracer currently acts on just {@code otlp} (and {@code none},
   * to disable export). Combining {@code none} with another exporter is not expected, so {@code
   * otlp} winning over {@code none} is a deliberate choice rather than an OTel rule. Supporting
   * more exporters would require revisiting how a list is resolved.
   */
  private enum Exporter {
    UNSET,
    UNSUPPORTED,
    NONE,
    OTLP
  }

  /** Merges the OpenTelemetry client and server headers to capture into a single list. */
  private String getOtelHeaders(String otelSuffix, String ddSysProp) {
    String clientTags =
        getOtelProperty("otel.instrumentation.http.client.capture-" + otelSuffix, ddSysProp);
    String serverTags =
        getOtelProperty("otel.instrumentation.http.server.capture-" + otelSuffix, ddSysProp);
    if (null == clientTags) {
      return serverTags;
    } else if (null == serverTags) {
      return clientTags;
    } else {
      return clientTags + ',' + serverTags;
    }
  }

  /**
   * Maps OpenTelemetry list of headers to Datadog header tags, preserving the expected tag name.
   */
  private static String mapHeaderTags(String tagPrefix, String headers) {
    if (null == headers) {
      return null;
    }

    StringBuilder buf = new StringBuilder();
    for (String header : parseOtelList(headers)) {
      buf.append(header).append(':').append(tagPrefix).append(header).append(',');
    }

    // remove trailing comma, mapping empty conversion to null
    return buf.length() > 1 ? buf.substring(0, buf.length() - 1) : null;
  }
}
