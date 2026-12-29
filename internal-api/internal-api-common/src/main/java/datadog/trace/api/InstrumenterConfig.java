package datadog.trace.api;

import static datadog.trace.api.ConfigDefaults.DEFAULT_API_SECURITY_ENDPOINT_COLLECTION_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_APPSEC_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_APPSEC_RASP_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_APP_LOGS_COLLECTION_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_CIVISIBILITY_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_CODE_ORIGIN_FOR_SPANS_INTERFACE_SUPPORT;
import static datadog.trace.api.ConfigDefaults.DEFAULT_DATA_JOBS_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_IAST_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_INTEGRATIONS_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_LLM_OBS_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_MEASURE_METHODS;
import static datadog.trace.api.ConfigDefaults.DEFAULT_MEASURE_NATIVE_METHODS;
import static datadog.trace.api.ConfigDefaults.DEFAULT_RESOLVER_RESET_INTERVAL;
import static datadog.trace.api.ConfigDefaults.DEFAULT_RUM_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_RUNTIME_CONTEXT_FIELD_INJECTION;
import static datadog.trace.api.ConfigDefaults.DEFAULT_RUNTIME_CONTEXT_MAP_PER_STORE;
import static datadog.trace.api.ConfigDefaults.DEFAULT_SDK_MODE;
import static datadog.trace.api.ConfigDefaults.DEFAULT_SERIALVERSIONUID_FIELD_INJECTION;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TELEMETRY_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_ANNOTATIONS;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_ANNOTATION_ASYNC;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_CAPTURE_QUERY_PARAMETERS;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_EXECUTORS_ALL;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_METHODS;
import static datadog.trace.api.ConfigDefaults.DEFAULT_TRACE_NATIVE_METHODS;
import static datadog.trace.api.ConfigDefaults.DEFAULT_USM_ENABLED;
import static datadog.trace.api.ConfigDefaults.DEFAULT_WEBSOCKET_MESSAGES_ENABLED;
import static datadog.trace.api.FeatureFlaggingSource.AGENTLESS;
import static datadog.trace.api.FeatureFlaggingSource.INVALID;
import static datadog.trace.api.FeatureFlaggingSource.REMOTE_CONFIG;
import static datadog.trace.api.FeatureFlaggingSource.UNSET;
import static datadog.trace.api.config.AppSecConfig.API_SECURITY_ENDPOINT_COLLECTION_ENABLED;
import static datadog.trace.api.config.AppSecConfig.APPSEC_ENABLED;
import static datadog.trace.api.config.AppSecConfig.APPSEC_RASP_ENABLED;
import static datadog.trace.api.config.CiVisibilityConfig.CIVISIBILITY_ENABLED;
import static datadog.trace.api.config.FeatureFlaggingConfig.EXPERIMENTAL_FLAGGING_PROVIDER_ENABLED;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_CONFIGURATION_SOURCE;
import static datadog.trace.api.config.FeatureFlaggingConfig.FEATURE_FLAGS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.AGENTLESS_LOG_SUBMISSION_ENABLED;
import static datadog.trace.api.config.GeneralConfig.APP_LOGS_COLLECTION_ENABLED;
import static datadog.trace.api.config.GeneralConfig.DATA_JOBS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.INTERNAL_EXIT_ON_FAILURE;
import static datadog.trace.api.config.GeneralConfig.SDK_MODE;
import static datadog.trace.api.config.GeneralConfig.TELEMETRY_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TRACE_DEBUG;
import static datadog.trace.api.config.GeneralConfig.TRACE_OTEL_SEMANTICS_ENABLED;
import static datadog.trace.api.config.GeneralConfig.TRACE_TRIAGE;
import static datadog.trace.api.config.GeneralConfig.TRIAGE_REPORT_TRIGGER;
import static datadog.trace.api.config.IastConfig.IAST_ENABLED;
import static datadog.trace.api.config.LlmObsConfig.LLMOBS_ENABLED;
import static datadog.trace.api.config.OtlpConfig.LOGS_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.METRICS_OTEL_ENABLED;
import static datadog.trace.api.config.OtlpConfig.TRACE_OTEL_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DIRECT_ALLOCATION_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_DIRECT_ALLOCATION_ENABLED_DEFAULT;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_ENABLED_DEFAULT;
import static datadog.trace.api.config.RumConfig.RUM_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.AKKA_FORK_JOIN_EXECUTOR_TASK_NAME;
import static datadog.trace.api.config.TraceInstrumentationConfig.AKKA_FORK_JOIN_POOL_NAME;
import static datadog.trace.api.config.TraceInstrumentationConfig.AKKA_FORK_JOIN_TASK_NAME;
import static datadog.trace.api.config.TraceInstrumentationConfig.AXIS_TRANSPORT_CLASS_NAME;
import static datadog.trace.api.config.TraceInstrumentationConfig.CODE_ORIGIN_FOR_SPANS_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.CODE_ORIGIN_FOR_SPANS_INTERFACE_SUPPORT;
import static datadog.trace.api.config.TraceInstrumentationConfig.DETAILED_INSTRUMENTATION_ERRORS;
import static datadog.trace.api.config.TraceInstrumentationConfig.EXPERIMENTAL_DEFER_INTEGRATIONS_UNTIL;
import static datadog.trace.api.config.TraceInstrumentationConfig.HTTP_URL_CONNECTION_CLASS_NAME;
import static datadog.trace.api.config.TraceInstrumentationConfig.INSTRUMENTATION_CONFIG_ID;
import static datadog.trace.api.config.TraceInstrumentationConfig.INTEGRATIONS_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.JAX_RS_ADDITIONAL_ANNOTATIONS;
import static datadog.trace.api.config.TraceInstrumentationConfig.JDBC_CONNECTION_CLASS_NAME;
import static datadog.trace.api.config.TraceInstrumentationConfig.JDBC_POOL_REPORT_VALIDATION_SPANS;
import static datadog.trace.api.config.TraceInstrumentationConfig.JDBC_POOL_WAITING_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.JDBC_PREPARED_STATEMENT_CLASS_NAME;
import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.MEASURE_METHODS;
import static datadog.trace.api.config.TraceInstrumentationConfig.MEASURE_NATIVE_METHODS;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_CACHE_CONFIG;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_CACHE_DIR;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_NAMES_ARE_UNIQUE;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_RESET_INTERVAL;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_SIMPLE_METHOD_GRAPH;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_USE_LOADCLASS;
import static datadog.trace.api.config.TraceInstrumentationConfig.RESOLVER_USE_URL_CACHES;
import static datadog.trace.api.config.TraceInstrumentationConfig.RUNTIME_CONTEXT_FIELD_INJECTION;
import static datadog.trace.api.config.TraceInstrumentationConfig.RUNTIME_CONTEXT_MAP_PER_STORE;
import static datadog.trace.api.config.TraceInstrumentationConfig.SERIALVERSIONUID_FIELD_INJECTION;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_ANNOTATIONS;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_ANNOTATION_ASYNC;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_CAPTURE_QUERY_PARAMETERS;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_CLASSES_EXCLUDE;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_CLASSES_EXCLUDE_FILE;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_CLASSLOADERS_DEFER;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_CLASSLOADERS_EXCLUDE;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_CODESOURCES_EXCLUDE;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_EXECUTORS;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_EXECUTORS_ALL;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_EXTENSIONS_PATH;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_METHODS;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_NATIVE_METHODS;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_PEKKO_SCHEDULER_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_THREAD_POOL_EXECUTORS_EXCLUDE;
import static datadog.trace.api.config.TraceInstrumentationConfig.TRACE_WEBSOCKET_MESSAGES_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.UNSAFE_CLASS_INJECTION;
import static datadog.trace.api.config.TraceInstrumentationConfig.VISITOR_CLASS_PARSING;
import static datadog.trace.api.config.UsmConfig.USM_ENABLED;
import static datadog.trace.util.CollectionUtils.tryMakeImmutableList;
import static datadog.trace.util.CollectionUtils.tryMakeImmutableSet;
import static java.lang.Boolean.FALSE;
import static java.util.Collections.singletonList;

import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.profiling.ProfilingEnablement;
import datadog.trace.api.telemetry.ConfigInversionMetricCollectorImpl;
import datadog.trace.api.telemetry.ConfigInversionMetricCollectorProvider;
import datadog.trace.api.telemetry.OtelEnvMetricCollectorImpl;
import datadog.trace.api.telemetry.OtelEnvMetricCollectorProvider;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This config is needed before instrumentation is applied
 *
 * <p>For example anything that changes what advice is applied, or what classes are instrumented
 *
 * <p>This config will be baked into native-images at build time, because instrumentation is also
 * baked in at that point
 *
 * <p>Config that is accessed from inside advice, for example during application runtime after the
 * advice has been applied, shouldn't be in {@link InstrumenterConfig} (it really should just be
 * config that must be there ahead of instrumentation)
 *
 * @see DynamicConfig for configuration that can be dynamically updated via remote-config
 * @see Config for other configurations
 */
@SuppressFBWarnings(
    value = "SING_SINGLETON_HAS_NONPRIVATE_CONSTRUCTOR",
    justification = "Instance also created in Config")
public class InstrumenterConfig {
  private static final Logger log = LoggerFactory.getLogger(InstrumenterConfig.class);

  static {
    // skip registration when building native-images as telemetry is not available
    if (!Platform.isNativeImageBuilder()) {
      ConfigInversionMetricCollectorProvider.register(
          ConfigInversionMetricCollectorImpl.getInstance());
    }
  }

  /**
   * Name of the opt-in Scala Promise integration that gives the context completing a {@code
   * Promise} priority over the context that registered callbacks on it. Defined here so that the
   * instrumentations enabling this mode and the ones that have to compensate for it cannot drift
   * apart.
   */
  private static final String SCALA_PROMISE_COMPLETION_PRIORITY =
      "scala_promise_completion_priority";

  private final ConfigProvider configProvider;

  private final boolean triageEnabled;

  private final boolean integrationsEnabled;
  private final boolean detailedInstrumentationErrors;

  private final boolean codeOriginEnabled;
  private final boolean codeOriginInterfaceSupport;
  private final boolean traceEnabled;
  private final SdkMode sdkMode;
  private final boolean traceOtelSemanticsEnabled;
  private final boolean traceOtelEnabled;
  private final boolean metricsOtelEnabled;
  private final boolean logsOtelEnabled;
  private final ProfilingEnablement profilingEnabled;
  private final boolean ciVisibilityEnabled;
  private final ProductActivation appSecActivation;
  private final ProductActivation iastActivation;
  private final boolean appSecRaspEnabled;
  private final boolean iastFullyDisabled;
  private final boolean usmEnabled;
  private final boolean telemetryEnabled;
  private final boolean llmObsEnabled;
  private final boolean featureFlaggingEnabled;
  private final FeatureFlaggingSource featureFlaggingConfigurationSource;

  private final String traceExtensionsPath;

  private final boolean traceExecutorsAll;
  private final List<String> traceExecutors;
  private final Set<String> traceThreadPoolExecutorsExclude;

  private final String jdbcPreparedStatementClassName;
  private final String jdbcConnectionClassName;
  private final boolean jdbcPoolWaitingEnabled;
  private final boolean jdbcPoolReportValidationSpans;
  private final boolean captureQueryParameters;

  private final String httpURLConnectionClassName;
  private final String axisTransportClassName;
  private final boolean websocketTracingEnabled;
  private final boolean pekkoSchedulerEnabled;

  private final String akkaForkJoinTaskName;
  private final String akkaForkJoinExecutorTaskName;
  private final String akkaForkJoinPoolName;

  private final boolean directAllocationProfilingEnabled;

  private final String instrumentationConfigId;

  private final List<String> excludedClasses;
  private final String excludedClassesFile;
  private final Set<String> excludedClassLoaders;
  private final List<String> excludedCodeSources;
  private final Set<String> deferredClassLoaders;

  private final String deferIntegrationsUntil;

  private final ResolverCacheConfig resolverCacheConfig;
  private final String resolverCacheDir;
  private final boolean resolverNamesAreUnique;
  private final boolean resolverSimpleMethodGraph;
  private final boolean resolverUseLoadClass;
  private final Boolean resolverUseUrlCaches;
  private final int resolverResetInterval;
  private final boolean visitorClassParsing;

  private final boolean unsafeClassInjection;

  private final boolean runtimeContextFieldInjection;
  private final boolean serialVersionUIDFieldInjection;
  private final boolean runtimeContextMapPerStore;

  private final String traceAnnotations;
  private final boolean traceAnnotationAsync;
  private final Map<String, Set<String>> traceMethods;
  private final Map<String, Set<String>> traceNativeMethods;
  private final Map<String, Set<String>> measureMethods;
  private final Map<String, Set<String>> measureNativeMethods;

  private final boolean internalExitOnFailure;

  private final Collection<String> additionalJaxRsAnnotations;

  private final boolean rumEnabled;
  private final boolean dataJobsEnabled;

  private final boolean agentlessLogSubmissionEnabled;
  private final boolean apiSecurityEndpointCollectionEnabled;

  private final boolean appLogsCollectionEnabled;
  private final boolean legacyContextManagerEnabled;
  private final boolean scalaPromiseCompletionPriorityEnabled;

  static {
    // Bind telemetry collector to config module before initializing ConfigProvider
    OtelEnvMetricCollectorProvider.register(OtelEnvMetricCollectorImpl.getInstance());
  }

  private InstrumenterConfig() {
    this(ConfigProvider.createDefault());
  }

  InstrumenterConfig(ConfigProvider configProvider) {
    this.configProvider = configProvider;

    if (null != configProvider.getString(TRIAGE_REPORT_TRIGGER)) {
      triageEnabled = true; // explicitly setting a trigger implies triage mode
    } else {
      // default to same state as debug mode, unless explicitly overridden
      boolean debugEnabled = configProvider.getBoolean(TRACE_DEBUG, false);
      triageEnabled = configProvider.getBoolean(TRACE_TRIAGE, debugEnabled);
    }

    integrationsEnabled =
        configProvider.getBoolean(INTEGRATIONS_ENABLED, DEFAULT_INTEGRATIONS_ENABLED);
    detailedInstrumentationErrors =
        configProvider.getBoolean(DETAILED_INSTRUMENTATION_ERRORS, false);

    codeOriginEnabled =
        configProvider.getBoolean(
            CODE_ORIGIN_FOR_SPANS_ENABLED, getDefaultCodeOriginForSpanEnabled());
    codeOriginInterfaceSupport =
        configProvider.getBoolean(
            CODE_ORIGIN_FOR_SPANS_INTERFACE_SUPPORT,
            DEFAULT_CODE_ORIGIN_FOR_SPANS_INTERFACE_SUPPORT);
    traceEnabled = configProvider.getBoolean(TRACE_ENABLED, DEFAULT_TRACE_ENABLED);
    // The product switch wins, then an explicit source, then the deprecated experimental toggle.
    final Boolean featureFlagsEnabled = configProvider.getBoolean(FEATURE_FLAGS_ENABLED);
    final FeatureFlaggingSource featureFlagsSource = featureFlaggingSource(configProvider);
    final Boolean legacyFeatureFlagsEnabled =
        configProvider.getBoolean(EXPERIMENTAL_FLAGGING_PROVIDER_ENABLED);
    if (FALSE.equals(featureFlagsEnabled) || featureFlagsSource != UNSET) {
      featureFlaggingEnabled = !FALSE.equals(featureFlagsEnabled) && featureFlagsSource != INVALID;
      featureFlaggingConfigurationSource = featureFlagsSource;
    } else if (legacyFeatureFlagsEnabled != null) {
      featureFlaggingEnabled = legacyFeatureFlagsEnabled;
      featureFlaggingConfigurationSource = legacyFeatureFlagsEnabled ? REMOTE_CONFIG : UNSET;
    } else {
      featureFlaggingEnabled = true;
      featureFlaggingConfigurationSource = AGENTLESS;
    }
    // OTEL_SDK_DISABLED=true turns off every OpenTelemetry signal, whatever its Datadog setting
    final boolean otelSdkEnabled = !configProvider.isOtelSdkDisabled();
    sdkMode = resolveSdkMode(configProvider);
    final boolean otelMode = sdkMode == SdkMode.OTEL;
    traceOtelEnabled = configProvider.getBoolean(TRACE_OTEL_ENABLED, otelMode) && otelSdkEnabled;
    metricsOtelEnabled =
        configProvider.getBoolean(METRICS_OTEL_ENABLED, otelMode) && otelSdkEnabled;
    logsOtelEnabled = configProvider.getBoolean(LOGS_OTEL_ENABLED, otelMode) && otelSdkEnabled;
    traceOtelSemanticsEnabled = configProvider.getBoolean(TRACE_OTEL_SEMANTICS_ENABLED, otelMode);

    profilingEnabled =
        ProfilingEnablement.of(
            configProvider.getString(PROFILING_ENABLED, String.valueOf(PROFILING_ENABLED_DEFAULT)));
    rumEnabled = configProvider.getBoolean(RUM_ENABLED, DEFAULT_RUM_ENABLED);
    dataJobsEnabled = configProvider.getBoolean(DATA_JOBS_ENABLED, DEFAULT_DATA_JOBS_ENABLED);

    appSecRaspEnabled = configProvider.getBoolean(APPSEC_RASP_ENABLED, DEFAULT_APPSEC_RASP_ENABLED);

    if (!Platform.isNativeImageBuilder()) {
      ciVisibilityEnabled =
          configProvider.getBoolean(CIVISIBILITY_ENABLED, DEFAULT_CIVISIBILITY_ENABLED);
      appSecActivation =
          ProductActivation.fromString(
              configProvider.getStringNotEmpty(APPSEC_ENABLED, DEFAULT_APPSEC_ENABLED));
      iastActivation =
          ProductActivation.fromString(
              configProvider.getStringNotEmpty(IAST_ENABLED, DEFAULT_IAST_ENABLED));
      final Boolean iastEnabled = configProvider.getBoolean(IAST_ENABLED);
      iastFullyDisabled = iastEnabled != null && !iastEnabled;
      usmEnabled = configProvider.getBoolean(USM_ENABLED, DEFAULT_USM_ENABLED);
      telemetryEnabled = configProvider.getBoolean(TELEMETRY_ENABLED, DEFAULT_TELEMETRY_ENABLED);
      llmObsEnabled = configProvider.getBoolean(LLMOBS_ENABLED, DEFAULT_LLM_OBS_ENABLED);
    } else {
      // disable these features in native-image
      ciVisibilityEnabled = false;
      appSecActivation = ProductActivation.FULLY_DISABLED;
      iastActivation = ProductActivation.FULLY_DISABLED;
      iastFullyDisabled = true;
      telemetryEnabled = false;
      usmEnabled = false;
      llmObsEnabled = false;
    }

    traceExtensionsPath = configProvider.getString(TRACE_EXTENSIONS_PATH);

    traceExecutorsAll = configProvider.getBoolean(TRACE_EXECUTORS_ALL, DEFAULT_TRACE_EXECUTORS_ALL);
    traceExecutors = tryMakeImmutableList(configProvider.getList(TRACE_EXECUTORS));
    traceThreadPoolExecutorsExclude =
        tryMakeImmutableSet(configProvider.getList(TRACE_THREAD_POOL_EXECUTORS_EXCLUDE));

    jdbcPreparedStatementClassName =
        configProvider.getString(JDBC_PREPARED_STATEMENT_CLASS_NAME, "");
    jdbcConnectionClassName = configProvider.getString(JDBC_CONNECTION_CLASS_NAME, "");
    jdbcPoolWaitingEnabled = configProvider.getBoolean(JDBC_POOL_WAITING_ENABLED, false);
    jdbcPoolReportValidationSpans =
        configProvider.getBoolean(JDBC_POOL_REPORT_VALIDATION_SPANS, false);
    captureQueryParameters =
        configProvider.getBoolean(
            TRACE_CAPTURE_QUERY_PARAMETERS, DEFAULT_TRACE_CAPTURE_QUERY_PARAMETERS);

    httpURLConnectionClassName = configProvider.getString(HTTP_URL_CONNECTION_CLASS_NAME, "");
    axisTransportClassName = configProvider.getString(AXIS_TRANSPORT_CLASS_NAME, "");

    akkaForkJoinTaskName = configProvider.getString(AKKA_FORK_JOIN_TASK_NAME, "");
    akkaForkJoinExecutorTaskName = configProvider.getString(AKKA_FORK_JOIN_EXECUTOR_TASK_NAME, "");
    akkaForkJoinPoolName = configProvider.getString(AKKA_FORK_JOIN_POOL_NAME, "");

    directAllocationProfilingEnabled =
        configProvider.getBoolean(
            PROFILING_DIRECT_ALLOCATION_ENABLED, PROFILING_DIRECT_ALLOCATION_ENABLED_DEFAULT);

    excludedClasses = tryMakeImmutableList(configProvider.getList(TRACE_CLASSES_EXCLUDE));
    excludedClassesFile = configProvider.getString(TRACE_CLASSES_EXCLUDE_FILE);
    excludedClassLoaders = tryMakeImmutableSet(configProvider.getList(TRACE_CLASSLOADERS_EXCLUDE));
    excludedCodeSources = tryMakeImmutableList(configProvider.getList(TRACE_CODESOURCES_EXCLUDE));
    deferredClassLoaders = tryMakeImmutableSet(configProvider.getList(TRACE_CLASSLOADERS_DEFER));

    deferIntegrationsUntil = configProvider.getString(EXPERIMENTAL_DEFER_INTEGRATIONS_UNTIL);

    resolverCacheConfig =
        configProvider.getEnum(
            RESOLVER_CACHE_CONFIG, ResolverCacheConfig.class, ResolverCacheConfig.MEMOS);
    resolverCacheDir = configProvider.getString(RESOLVER_CACHE_DIR);
    resolverNamesAreUnique = configProvider.getBoolean(RESOLVER_NAMES_ARE_UNIQUE, false);
    resolverSimpleMethodGraph =
        // use simpler approach everywhere except GraalVM, where it affects reachability analysis
        configProvider.getBoolean(RESOLVER_SIMPLE_METHOD_GRAPH, !Platform.isNativeImageBuilder());
    resolverUseLoadClass = configProvider.getBoolean(RESOLVER_USE_LOADCLASS, true);
    resolverUseUrlCaches = configProvider.getBoolean(RESOLVER_USE_URL_CACHES);
    resolverResetInterval =
        Platform.isNativeImageBuilder()
            ? 0
            : configProvider.getInteger(RESOLVER_RESET_INTERVAL, DEFAULT_RESOLVER_RESET_INTERVAL);

    unsafeClassInjection = configProvider.getBoolean(UNSAFE_CLASS_INJECTION, false);
    visitorClassParsing = configProvider.getBoolean(VISITOR_CLASS_PARSING, false);

    runtimeContextFieldInjection =
        configProvider.getBoolean(
            RUNTIME_CONTEXT_FIELD_INJECTION, DEFAULT_RUNTIME_CONTEXT_FIELD_INJECTION);
    serialVersionUIDFieldInjection =
        configProvider.getBoolean(
            SERIALVERSIONUID_FIELD_INJECTION, DEFAULT_SERIALVERSIONUID_FIELD_INJECTION);
    runtimeContextMapPerStore =
        configProvider.getBoolean(
            RUNTIME_CONTEXT_MAP_PER_STORE, DEFAULT_RUNTIME_CONTEXT_MAP_PER_STORE);

    instrumentationConfigId = configProvider.getString(INSTRUMENTATION_CONFIG_ID, "");

    traceAnnotations = configProvider.getString(TRACE_ANNOTATIONS, DEFAULT_TRACE_ANNOTATIONS);
    traceAnnotationAsync =
        configProvider.getBoolean(TRACE_ANNOTATION_ASYNC, DEFAULT_TRACE_ANNOTATION_ASYNC);
    traceMethods =
        MethodFilterConfigParser.parse(
            configProvider.getString(TRACE_METHODS, DEFAULT_TRACE_METHODS));
    traceNativeMethods =
        MethodFilterConfigParser.parse(
            configProvider.getString(TRACE_NATIVE_METHODS, DEFAULT_TRACE_NATIVE_METHODS));
    measureMethods =
        MethodFilterConfigParser.parse(
            configProvider.getString(MEASURE_METHODS, DEFAULT_MEASURE_METHODS));
    measureNativeMethods =
        MethodFilterConfigParser.parse(
            configProvider.getString(MEASURE_NATIVE_METHODS, DEFAULT_MEASURE_NATIVE_METHODS));
    internalExitOnFailure = configProvider.getBoolean(INTERNAL_EXIT_ON_FAILURE, false);

    this.additionalJaxRsAnnotations =
        tryMakeImmutableSet(configProvider.getList(JAX_RS_ADDITIONAL_ANNOTATIONS));
    this.websocketTracingEnabled =
        configProvider.getBoolean(
            TRACE_WEBSOCKET_MESSAGES_ENABLED, DEFAULT_WEBSOCKET_MESSAGES_ENABLED);
    this.pekkoSchedulerEnabled = configProvider.getBoolean(TRACE_PEKKO_SCHEDULER_ENABLED, false);

    agentlessLogSubmissionEnabled =
        configProvider.getBoolean(AGENTLESS_LOG_SUBMISSION_ENABLED, false);

    apiSecurityEndpointCollectionEnabled =
        configProvider.getBoolean(
            API_SECURITY_ENDPOINT_COLLECTION_ENABLED,
            DEFAULT_API_SECURITY_ENDPOINT_COLLECTION_ENABLED);

    appLogsCollectionEnabled =
        configProvider.getBoolean(APP_LOGS_COLLECTION_ENABLED, DEFAULT_APP_LOGS_COLLECTION_ENABLED);

    legacyContextManagerEnabled = configProvider.getBoolean(LEGACY_CONTEXT_MANAGER_ENABLED, true);

    scalaPromiseCompletionPriorityEnabled =
        isIntegrationEnabled(singletonList(SCALA_PROMISE_COMPLETION_PRIORITY), false);
  }

  public boolean isCodeOriginEnabled() {
    return codeOriginEnabled;
  }

  public boolean isCodeOriginInterfaceSupport() {
    return codeOriginInterfaceSupport;
  }

  public boolean isTriageEnabled() {
    return triageEnabled;
  }

  public boolean isIntegrationsEnabled() {
    return integrationsEnabled;
  }

  public boolean isDetailedInstrumentationErrors() {
    return detailedInstrumentationErrors;
  }

  /**
   * isIntegrationEnabled determines whether an integration under the specified name(s) is enabled
   * according to the following list of configurations, from highest to lowest precedence:
   * trace.name.enabled, trace.integration.name.enabled, integration.name.enabled. If none of these
   * configurations is set, the defaultEnabled value is used. All system properties take precedence
   * over all env vars.
   *
   * @param integrationNames the name(s) that represent(s) the integration
   * @param defaultEnabled true if enabled by default, else false
   * @return boolean on whether the integration is enabled
   */
  public boolean isIntegrationEnabled(
      final Iterable<String> integrationNames, final boolean defaultEnabled) {
    // If default is enabled, we want to disable individually.
    // If default is disabled, we want to enable individually.
    boolean anyEnabled = defaultEnabled;
    for (final String name : integrationNames) {
      final String primaryKey = "trace." + name + ".enabled";
      final String[] aliases = {
        "trace.integration." + name + ".enabled", "integration." + name + ".enabled"
      }; // listed in order of precedence
      final boolean configEnabled = configProvider.getBoolean(primaryKey, defaultEnabled, aliases);
      if (defaultEnabled) {
        anyEnabled &= configEnabled;
      } else {
        anyEnabled |= configEnabled;
      }
    }
    return anyEnabled;
  }

  /**
   * Whether the Scala Promise instrumentation gives the context completing a {@code Promise}
   * priority over the context that registered callbacks on it.
   *
   * <p>This mode associates the completing context with the resolved {@code Try} itself, so it is
   * also read by instrumentations that must keep such an association from reaching a framework
   * callback.
   *
   * @return {@code true} if completion-priority propagation is enabled, else {@code false}
   */
  public boolean isScalaPromiseCompletionPriorityEnabled() {
    return scalaPromiseCompletionPriorityEnabled;
  }

  public boolean isIntegrationShortcutMatchingEnabled(
      final Iterable<String> integrationNames, final boolean defaultEnabled) {
    return configProvider.isEnabled(
        integrationNames, "integration.", ".matching.shortcut.enabled", defaultEnabled);
  }

  public boolean isTraceEnabled() {
    return traceEnabled;
  }

  public boolean isFeatureFlaggingEnabled() {
    return featureFlaggingEnabled;
  }

  /**
   * @return the Feature Flags configuration source, {@link FeatureFlaggingSource#UNSET} when none
   *     is configured or {@link FeatureFlaggingSource#INVALID} when unsupported.
   */
  public FeatureFlaggingSource getFeatureFlaggingConfigurationSource() {
    return featureFlaggingConfigurationSource;
  }

  private static SdkMode resolveSdkMode(final ConfigProvider configProvider) {
    final String value = configProvider.getString(SDK_MODE, DEFAULT_SDK_MODE);
    final SdkMode mode = SdkMode.parse(value);
    if (mode != null) {
      return mode;
    }
    final String message =
        "DD_SDK_MODE is set to the invalid value '"
            + visible(value)
            + "'. Valid values are 'datadog' and 'otel' (or its alias 'opentelemetry'). Using 'datadog'.";
    log.warn(message);
    return SdkMode.DATADOG;
  }

  /** Renders control characters and line breaks visibly, so a value cannot forge log lines. */
  static String visible(final String value) {
    final StringBuilder rendered = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c == '\n') {
        rendered.append("\\n");
      } else if (c == '\r') {
        rendered.append("\\r");
      } else if (c == '\t') {
        rendered.append("\\t");
      } else if (Character.isISOControl(c)) {
        final String hex = Integer.toHexString(c);
        rendered.append("\\u").append("0000", hex.length(), 4).append(hex);
      } else {
        rendered.append(c);
      }
    }
    return rendered.toString();
  }

  private static FeatureFlaggingSource featureFlaggingSource(final ConfigProvider configProvider) {
    final String value = configProvider.getString(FEATURE_FLAGS_CONFIGURATION_SOURCE);
    if (value == null || value.trim().isEmpty()) {
      return UNSET;
    }
    final FeatureFlaggingSource source =
        configProvider.getEnum(
            FEATURE_FLAGS_CONFIGURATION_SOURCE, FeatureFlaggingSource.class, INVALID);
    // UNSET is not a valid value to configure.
    return source == UNSET ? INVALID : source;
  }

  public SdkMode getSdkMode() {
    return sdkMode;
  }

  public boolean isTraceOtelEnabled() {
    return traceOtelEnabled;
  }

  public boolean isTraceOtelSemanticsEnabled() {
    return traceOtelSemanticsEnabled;
  }

  public boolean isMetricsOtelEnabled() {
    return metricsOtelEnabled;
  }

  public boolean isLogsOtelEnabled() {
    return logsOtelEnabled;
  }

  public boolean isProfilingEnabled() {
    return profilingEnabled.isActive();
  }

  public boolean isCiVisibilityEnabled() {
    return ciVisibilityEnabled;
  }

  public boolean isRaspEnabled() {
    return getAppSecActivation() == ProductActivation.FULLY_ENABLED && isAppSecRaspEnabled();
  }

  public boolean isAppSecRaspEnabled() {
    return appSecRaspEnabled;
  }

  public ProductActivation getAppSecActivation() {
    return appSecActivation;
  }

  public ProductActivation getIastActivation() {
    return iastActivation;
  }

  public boolean isIastFullyDisabled() {
    return iastFullyDisabled;
  }

  public boolean isLlmObsEnabled() {
    return llmObsEnabled;
  }

  public boolean isUsmEnabled() {
    return usmEnabled;
  }

  public boolean isTelemetryEnabled() {
    return telemetryEnabled;
  }

  public String getTraceExtensionsPath() {
    return traceExtensionsPath;
  }

  public boolean isTraceExecutorsAll() {
    return traceExecutorsAll;
  }

  public List<String> getTraceExecutors() {
    return traceExecutors;
  }

  public Set<String> getTraceThreadPoolExecutorsExclude() {
    return traceThreadPoolExecutorsExclude;
  }

  public String getJdbcPreparedStatementClassName() {
    return jdbcPreparedStatementClassName;
  }

  public String getJdbcConnectionClassName() {
    return jdbcConnectionClassName;
  }

  public boolean isJdbcPoolWaitingEnabled() {
    return jdbcPoolWaitingEnabled;
  }

  /** Whether connection pools' liveness checks keep their spans; they're muted by default. */
  public boolean isJdbcPoolReportValidationSpans() {
    return jdbcPoolReportValidationSpans;
  }

  public boolean isCaptureQueryParameters() {
    return captureQueryParameters;
  }

  public String getHttpURLConnectionClassName() {
    return httpURLConnectionClassName;
  }

  public String getAxisTransportClassName() {
    return axisTransportClassName;
  }

  public String getAkkaForkJoinTaskName() {
    return akkaForkJoinTaskName;
  }

  public String getAkkaForkJoinExecutorTaskName() {
    return akkaForkJoinExecutorTaskName;
  }

  public String getAkkaForkJoinPoolName() {
    return akkaForkJoinPoolName;
  }

  public boolean isDirectAllocationProfilingEnabled() {
    return directAllocationProfilingEnabled;
  }

  public List<String> getExcludedClasses() {
    return excludedClasses;
  }

  public String getExcludedClassesFile() {
    return excludedClassesFile;
  }

  public Set<String> getExcludedClassLoaders() {
    return excludedClassLoaders;
  }

  public List<String> getExcludedCodeSources() {
    return excludedCodeSources;
  }

  public Set<String> getDeferredClassLoaders() {
    return deferredClassLoaders;
  }

  public String deferIntegrationsUntil() {
    return deferIntegrationsUntil;
  }

  public int getResolverNoMatchesSize() {
    return resolverCacheConfig.noMatchesSize();
  }

  public int getResolverVisibilitySize() {
    return resolverCacheConfig.visibilitySize();
  }

  public boolean isResolverMemoizingEnabled() {
    return resolverCacheConfig.memoPoolSize() > 0;
  }

  public int getResolverMemoPoolSize() {
    return resolverCacheConfig.memoPoolSize();
  }

  public boolean isResolverOutliningEnabled() {
    return resolverCacheConfig.outlinePoolSize() > 0;
  }

  public int getResolverOutlinePoolSize() {
    return resolverCacheConfig.outlinePoolSize();
  }

  public int getResolverTypePoolSize() {
    return resolverCacheConfig.typePoolSize();
  }

  public String getResolverCacheDir() {
    return resolverCacheDir;
  }

  public boolean isUnsafeClassInjection() {
    return unsafeClassInjection;
  }

  public boolean isVisitorClassParsing() {
    return visitorClassParsing;
  }

  public String getInstrumentationConfigId() {
    return instrumentationConfigId;
  }

  public boolean isResolverNamesAreUnique() {
    return resolverNamesAreUnique;
  }

  public boolean isResolverSimpleMethodGraph() {
    return resolverSimpleMethodGraph;
  }

  public boolean isResolverUseLoadClass() {
    return resolverUseLoadClass;
  }

  public Boolean isResolverUseUrlCaches() {
    return resolverUseUrlCaches;
  }

  public int getResolverResetInterval() {
    return resolverResetInterval;
  }

  public boolean isRuntimeContextFieldInjection() {
    return runtimeContextFieldInjection;
  }

  public boolean isSerialVersionUIDFieldInjection() {
    return serialVersionUIDFieldInjection;
  }

  public boolean isRuntimeContextMapPerStore() {
    return runtimeContextMapPerStore;
  }

  public String getTraceAnnotations() {
    return traceAnnotations;
  }

  public Collection<String> getAdditionalJaxRsAnnotations() {
    return additionalJaxRsAnnotations;
  }

  public boolean isWebsocketTracingEnabled() {
    return websocketTracingEnabled;
  }

  public boolean isPekkoSchedulerEnabled() {
    return pekkoSchedulerEnabled;
  }

  /**
   * Check whether asynchronous result types are supported with @Trace annotation.
   *
   * @return {@code true} if supported, {@code false} otherwise.
   */
  public boolean isTraceAnnotationAsync() {
    return traceAnnotationAsync;
  }

  public Map<String, Set<String>> getTraceMethods() {
    return traceMethods;
  }

  public Map<String, Set<String>> getTraceNativeMethods() {
    return traceNativeMethods;
  }

  public Map<String, Set<String>> getMeasureMethods() {
    return measureMethods;
  }

  public Map<String, Set<String>> getMeasureNativeMethods() {
    return measureNativeMethods;
  }

  public boolean isMethodMeasured(Method method) {
    if (this.measureMethods.isEmpty()) {
      return false;
    }
    String clazz = method.getDeclaringClass().getName();
    Set<String> methods = this.measureMethods.get(clazz);
    return methods != null && (methods.contains(method.getName()) || methods.contains("*"));
  }

  public boolean isInternalExitOnFailure() {
    return internalExitOnFailure;
  }

  public boolean isLegacyInstrumentationEnabled(
      final boolean defaultEnabled, final String... integrationNames) {
    return configProvider.isEnabled(
        Arrays.asList(integrationNames), "", ".legacy.tracing.enabled", defaultEnabled);
  }

  public boolean isRumEnabled() {
    return rumEnabled;
  }

  public boolean isDataJobsEnabled() {
    return dataJobsEnabled;
  }

  public boolean isAgentlessLogSubmissionEnabled() {
    return agentlessLogSubmissionEnabled;
  }

  public boolean isApiSecurityEndpointCollectionEnabled() {
    return apiSecurityEndpointCollectionEnabled;
  }

  public boolean isAppLogsCollectionEnabled() {
    return appLogsCollectionEnabled;
  }

  public boolean isLegacyContextManagerEnabled() {
    return legacyContextManagerEnabled;
  }

  // This has to be placed after all other static fields to give them a chance to initialize
  private static final InstrumenterConfig INSTANCE =
      new InstrumenterConfig(
          Platform.isNativeImageBuilder()
              ? ConfigProvider.withoutCollector()
              : ConfigProvider.getInstance());

  public static boolean getDefaultCodeOriginForSpanEnabled() {
    if (JavaVirtualMachine.isJavaVersionAtLeast(21)) {
      // activate by default Code Origin only for JDK21+
      return true;
    }
    return false;
  }

  public static InstrumenterConfig get() {
    return INSTANCE;
  }

  @Override
  public String toString() {
    return "InstrumenterConfig{"
        + "integrationsEnabled="
        + integrationsEnabled
        + ", traceEnabled="
        + traceEnabled
        + ", sdkMode="
        + sdkMode
        + ", traceOtelEnabled="
        + traceOtelEnabled
        + ", traceOtelSemanticsEnabled="
        + traceOtelSemanticsEnabled
        + ", metricsOtelEnabled="
        + metricsOtelEnabled
        + ", logsOtelEnabled="
        + logsOtelEnabled
        + ", profilingEnabled="
        + profilingEnabled
        + ", ciVisibilityEnabled="
        + ciVisibilityEnabled
        + ", appSecActivation="
        + appSecActivation
        + ", iastActivation="
        + iastActivation
        + ", usmEnabled="
        + usmEnabled
        + ", telemetryEnabled="
        + telemetryEnabled
        + ", traceExtensionsPath="
        + traceExtensionsPath
        + ", traceExecutorsAll="
        + traceExecutorsAll
        + ", traceExecutors="
        + traceExecutors
        + ", jdbcPreparedStatementClassName='"
        + jdbcPreparedStatementClassName
        + '\''
        + ", jdbcConnectionClassName='"
        + jdbcConnectionClassName
        + '\''
        + ", jdbcPoolWaitingEnabled="
        + jdbcPoolWaitingEnabled
        + ", jdbcPoolReportValidationSpans="
        + jdbcPoolReportValidationSpans
        + ", captureQueryParameters="
        + captureQueryParameters
        + ", httpURLConnectionClassName='"
        + httpURLConnectionClassName
        + '\''
        + ", axisTransportClassName='"
        + axisTransportClassName
        + '\''
        + ", excludedClasses="
        + excludedClasses
        + ", excludedClassesFile="
        + excludedClassesFile
        + ", excludedClassLoaders="
        + excludedClassLoaders
        + ", excludedCodeSources="
        + excludedCodeSources
        + ", deferredClassLoaders="
        + deferredClassLoaders
        + ", deferIntegrationsUntil="
        + deferIntegrationsUntil
        + ", resolverCacheConfig="
        + resolverCacheConfig
        + ", resolverCacheDir="
        + resolverCacheDir
        + ", resolverNamesAreUnique="
        + resolverNamesAreUnique
        + ", resolverSimpleMethodGraph="
        + resolverSimpleMethodGraph
        + ", resolverUseLoadClass="
        + resolverUseLoadClass
        + ", resolverUseUrlCaches="
        + resolverUseUrlCaches
        + ", resolverResetInterval="
        + resolverResetInterval
        + ", runtimeContextFieldInjection="
        + runtimeContextFieldInjection
        + ", serialVersionUIDFieldInjection="
        + serialVersionUIDFieldInjection
        + ", runtimeContextMapPerStore="
        + runtimeContextMapPerStore
        + ", codeOriginEnabled="
        + codeOriginEnabled
        + ", traceAnnotations='"
        + traceAnnotations
        + '\''
        + ", traceAnnotationAsync="
        + traceAnnotationAsync
        + ", traceMethods='"
        + traceMethods
        + '\''
        + ", traceNativeMethods='"
        + traceNativeMethods
        + '\''
        + ", measureMethods= '"
        + measureMethods
        + '\''
        + ", measureNativeMethods= '"
        + measureNativeMethods
        + '\''
        + ", internalExitOnFailure="
        + internalExitOnFailure
        + ", additionalJaxRsAnnotations="
        + additionalJaxRsAnnotations
        + ", websocketTracingEnabled="
        + websocketTracingEnabled
        + ", pekkoSchedulerEnabled="
        + pekkoSchedulerEnabled
        + ", rumEnabled="
        + rumEnabled
        + ", dataJobsEnabled="
        + dataJobsEnabled
        + ", apiSecurityEndpointCollectionEnabled="
        + apiSecurityEndpointCollectionEnabled
        + ", legacyContextManagerEnabled="
        + legacyContextManagerEnabled
        + ", scalaPromiseCompletionPriorityEnabled="
        + scalaPromiseCompletionPriorityEnabled
        + '}';
  }
}
