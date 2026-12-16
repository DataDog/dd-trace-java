package datadog.trace.instrumentation.graal.nativeimage;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.api.config.GeneralConfig.SERVICE_NAME;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;

import datadog.environment.SystemProperties;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.env.CapturedEnvironment;
import java.util.Arrays;
import java.util.List;
import net.bytebuddy.asm.Advice;

public final class NativeImageGeneratorRunnerInstrumentation
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  @Override
  public String instrumentedType() {
    return "com.oracle.svm.hosted.NativeImageGeneratorRunner";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("main")),
        NativeImageGeneratorRunnerInstrumentation.class.getName() + "$ArgsAdvice");
    transformer.applyAdvice(
        isMethod().and(named("extractDriverArguments")),
        NativeImageGeneratorRunnerInstrumentation.class.getName() + "$ExtractedArgsAdvice");
  }

  public static class ArgsAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(value = 0, readOnly = false) String[] args) {
      int oldLength = args.length;

      // attempt to extract configured image name, so we can use it for the service name
      for (int i = 0; i < oldLength; i++) {
        if (args[i].startsWith("-H:Name=")) {
          String name = args[i].substring(8);
          CapturedEnvironment.get().getProperties().put(SERVICE_NAME, name);
          break;
        }
      }

      // !!! Important - if you add more args entries here, make sure to update the array copy below
      args =
          Arrays.copyOf(
              args, oldLength + 5 + (InstrumenterConfig.get().isProfilingEnabled() ? 1 : 0));

      args[oldLength++] = "-H:+AddAllCharsets";
      args[oldLength++] = "-H:EnableURLProtocols=http";
      // placeholder to trigger resource scanning, ResourcesFeatureInstrumentation does the rest
      args[oldLength++] = "-H:IncludeResources=.*dd-.*version$";
      args[oldLength++] =
          "-H:ReflectionConfigurationResources="
              + "META-INF/native-image/com.datadoghq/dd-java-agent/reflect-config.json";

      String contextStoresInitialization =
          InstrumenterConfig.get().isRuntimeContextMapPerStore()
              ? "datadog.trace.bootstrap.FieldBackedContextStores:build_time,"
                  + "datadog.trace.bootstrap.FieldBackedContextStore:build_time,"
                  + "datadog.trace.bootstrap.WeakMapPerStore:build_time,"
                  + "datadog.trace.agent.tooling.WeakMaps$Adapter:build_time,"
                  + "com.blogspot.mydailyjava.weaklockfree.WeakConcurrentMap:build_time,"
                  + "com.blogspot.mydailyjava.weaklockfree.WeakConcurrentMap$1:build_time,"
              : "datadog.trace.bootstrap.BoxedContextStores:build_time,"
                  + "datadog.trace.bootstrap.BoxedContextStore:build_time,";

      args[oldLength++] =
          "-H:ClassInitialization="
              + contextStoresInitialization
              // The MXBeanLookup substitution creates an empty map in the image heap.
              // Strict image-heap handling (default since GraalVM for JDK 22) requires its type
              // to be explicitly build-time initialized. The legacy policy in JDK 17/21 inferred
              // this automatically because WeakIdentityHashMap has no static initializer.
              + "com.sun.jmx.mbeanserver.WeakIdentityHashMap:build_time,"
              + "com.datadog.profiling.controller.openjdk.events.AvailableProcessorCoresEvent:build_time,"
              + "com.datadog.profiling.controller.openjdk.events.DeadlockEvent:build_time,"
              + "com.datadog.profiling.controller.openjdk.events.ProfilerSettingEvent:build_time,"
              + "com.datadog.profiling.controller.openjdk.events.EndpointEvent:build_time,"
              + "com.datadog.profiling.controller.openjdk.events.QueueTimeEvent:build_time,"
              + "com.datadog.profiling.controller.openjdk.events.TimelineEvent:build_time,"
              + "com.datadog.profiling.controller.openjdk.events.SmapEntryEvent:build_time,"
              + "datadog.config.Config:rerun,"
              + "datadog.config.ConfigOrigin:build_time,"
              + "datadog.config.FrozenConfig:build_time,"
              + "datadog.config.internal.ConfigInternals:rerun,"
              + "datadog.config.internal.ConfigResolver:rerun,"
              + "datadog.config.internal.ConfigResolver$Candidate:build_time,"
              + "datadog.config.internal.ConfigResolver$ResolvedSource:build_time,"
              + "datadog.config.internal.Conversion:rerun,"
              + "datadog.config.internal.MapFormat:rerun,"
              + "datadog.config.internal.ValueParsing:build_time,"
              + "datadog.config.source.ConfigSource:build_time,"
              + "datadog.config.source.EnvironmentConfigSource:rerun,"
              + "datadog.config.source.MapConfigSource:rerun,"
              + "datadog.config.source.PropertiesConfigSource:rerun,"
              + "datadog.config.source.SystemPropertiesConfigSource:rerun,"
              + "datadog.context.ContextKey:build_time,"
              + "datadog.context.ContextProviders$ProvidedManager:build_time,"
              + "datadog.environment.JavaVirtualMachine:rerun,"
              + "datadog.environment.OperatingSystem:rerun,"
              + "datadog.environment.OperatingSystem$Architecture:rerun,"
              + "datadog.instrument.fieldinject.GlobalObjectStore:build_time,"
              + "datadog.instrument.fieldinject.GlobalObjectStore$LookupKey:build_time,"
              + "datadog.instrument.fieldinject.GlobalObjectStore$LookupKeyCache:build_time,"
              + "datadog.trace.agent.core.tagprocessor.TagsPostProcessorFactory$Lazy:run_time,"
              + "datadog.trace.api.Config:rerun,"
              // Each config group loaded in the image builder, such as by the legacy Config, and
              // its descriptor are initialized there and must both be listed here: the key
              // constant of the group gives the group class a static initializer.
              // TODO(CFG-11) Derive these entries from the config groups, not two lines per group.
              + "datadog.trace.api.aiguard.AIGuardConfig:rerun,"
              + "datadog.trace.api.aiguard.AIGuardConfigDescriptor:rerun,"
              + "datadog.trace.api.appsec.ApiSecurityConfig:rerun,"
              + "datadog.trace.api.appsec.ApiSecurityConfigDescriptor:rerun,"
              + "datadog.trace.api.appsec.AppSecConfig:rerun,"
              + "datadog.trace.api.appsec.AppSecConfigDescriptor:rerun,"
              + "datadog.trace.api.appsec.ScaConfig:rerun,"
              + "datadog.trace.api.appsec.ScaConfigDescriptor:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityBuildConfig:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityBuildConfigDescriptor:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityConfig:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityConfigDescriptor:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityCoverageConfig:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityCoverageConfigDescriptor:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityExecutionConfig:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityExecutionConfigDescriptor:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityGitConfig:rerun,"
              + "datadog.trace.api.civisibility.CiVisibilityGitConfigDescriptor:rerun,"
              + "datadog.trace.api.crashtracking.CrashTrackingConfig:rerun,"
              + "datadog.trace.api.crashtracking.CrashTrackingConfigDescriptor:rerun,"
              + "datadog.trace.api.ddagent.AgentConnectionConfig:rerun,"
              + "datadog.trace.api.ddagent.AgentConnectionConfigDescriptor:rerun,"
              + "datadog.trace.api.debugger.CodeOriginConfig:rerun,"
              + "datadog.trace.api.debugger.CodeOriginConfigDescriptor:rerun,"
              + "datadog.trace.api.debugger.DistributedDebuggerConfig:rerun,"
              + "datadog.trace.api.debugger.DistributedDebuggerConfigDescriptor:rerun,"
              + "datadog.trace.api.debugger.DynamicInstrumentationConfig:rerun,"
              + "datadog.trace.api.debugger.DynamicInstrumentationConfigDescriptor:rerun,"
              + "datadog.trace.api.debugger.ExceptionReplayConfig:rerun,"
              + "datadog.trace.api.debugger.ExceptionReplayConfigDescriptor:rerun,"
              + "datadog.trace.api.debugger.SymbolDatabaseConfig:rerun,"
              + "datadog.trace.api.debugger.SymbolDatabaseConfigDescriptor:rerun,"
              + "datadog.trace.api.debugger.ThirdPartyLibrariesConfig:rerun,"
              + "datadog.trace.api.debugger.ThirdPartyLibrariesConfigDescriptor:rerun,"
              + "datadog.trace.api.dogstatsd.DogStatsDConfig:rerun,"
              + "datadog.trace.api.dogstatsd.DogStatsDConfigDescriptor:rerun,"
              + "datadog.trace.api.featureflag.FeatureFlaggingConfig:rerun,"
              + "datadog.trace.api.featureflag.FeatureFlaggingConfigDescriptor:rerun,"
              + "datadog.trace.api.iast.IastConfig:rerun,"
              + "datadog.trace.api.iast.IastConfigDescriptor:rerun,"
              + "datadog.trace.api.instrumentation.InstrumentationConfig:rerun,"
              + "datadog.trace.api.instrumentation.InstrumentationConfigDescriptor:rerun,"
              + "datadog.trace.api.intake.IntakeConfig:rerun,"
              + "datadog.trace.api.intake.IntakeConfigDescriptor:rerun,"
              + "datadog.trace.api.jmx.JmxFetchConfig:rerun,"
              + "datadog.trace.api.jmx.JmxFetchConfigDescriptor:rerun,"
              + "datadog.trace.api.llmobs.LLMObsConfig:rerun,"
              + "datadog.trace.api.llmobs.LLMObsConfigDescriptor:rerun,"
              + "datadog.trace.api.naming.NamingConfig:rerun,"
              + "datadog.trace.api.naming.NamingConfigDescriptor:rerun,"
              + "datadog.trace.api.otlp.OtlpLogsConfig:rerun,"
              + "datadog.trace.api.otlp.OtlpLogsConfigDescriptor:rerun,"
              + "datadog.trace.api.otlp.OtlpMetricsConfig:rerun,"
              + "datadog.trace.api.otlp.OtlpMetricsConfigDescriptor:rerun,"
              + "datadog.trace.api.otlp.OtlpTracesConfig:rerun,"
              + "datadog.trace.api.otlp.OtlpTracesConfigDescriptor:rerun,"
              + "datadog.trace.api.profiling.DatadogProfilerConfig:rerun,"
              + "datadog.trace.api.profiling.DatadogProfilerConfigDescriptor:rerun,"
              + "datadog.trace.api.profiling.JfrProfilerConfig:rerun,"
              + "datadog.trace.api.profiling.JfrProfilerConfigDescriptor:rerun,"
              + "datadog.trace.api.profiling.ProfilingConfig:rerun,"
              + "datadog.trace.api.profiling.ProfilingConfigDescriptor:rerun,"
              + "datadog.trace.api.propagation.PropagationConfig:rerun,"
              + "datadog.trace.api.propagation.PropagationConfigDescriptor:rerun,"
              + "datadog.trace.api.remoteconfig.RemoteConfigConfig:rerun,"
              + "datadog.trace.api.remoteconfig.RemoteConfigConfigDescriptor:rerun,"
              + "datadog.trace.api.rum.RumConfig:rerun,"
              + "datadog.trace.api.rum.RumConfigDescriptor:rerun,"
              + "datadog.trace.api.rum.RumSdkConfig:rerun,"
              + "datadog.trace.api.rum.RumSdkConfigDescriptor:rerun,"
              + "datadog.trace.api.sampling.SamplingConfig:rerun,"
              + "datadog.trace.api.sampling.SamplingConfigDescriptor:rerun,"
              + "datadog.trace.api.service.ServiceIdentityConfig:rerun,"
              + "datadog.trace.api.service.ServiceIdentityConfigDescriptor:rerun,"
              + "datadog.trace.api.stats.TraceStatsConfig:rerun,"
              + "datadog.trace.api.stats.TraceStatsConfigDescriptor:rerun,"
              + "datadog.trace.api.telemetry.TelemetryConfig:rerun,"
              + "datadog.trace.api.telemetry.TelemetryConfigDescriptor:rerun,"
              + "datadog.trace.api.tracer.TracerInternalsConfig:rerun,"
              + "datadog.trace.api.tracer.TracerInternalsConfigDescriptor:rerun,"
              + "datadog.trace.api.writer.WriterConfig:rerun,"
              + "datadog.trace.api.writer.WriterConfigDescriptor:rerun,"
              + "datadog.trace.api.Platform:rerun,"
              + "datadog.trace.api.Platform$Captured:build_time,"
              + "datadog.trace.api.env.CapturedEnvironment:build_time,"
              + "datadog.trace.api.env.CapturedEnvironment$ProcessInfo:build_time,"
              + "datadog.trace.api.ConfigCollector:rerun,"
              + "datadog.trace.api.ConfigDefaults:build_time,"
              + "datadog.trace.api.ConfigSetting:build_time,"
              + "datadog.trace.api.ProtocolVersion:build_time,"
              + "datadog.trace.api.config.OtlpConfig$Protocol:build_time,"
              + "datadog.trace.api.config.OtlpConfig$Temporality:build_time,"
              + "datadog.trace.api.config.ProfilingConfig:rerun,"
              + "datadog.trace.api.EventTracker:build_time,"
              + "datadog.trace.api.GlobalConfig:rerun,"
              + "datadog.trace.api.GlobalConfig$FrozenBuildTimeValues:build_time,"
              + "datadog.trace.api.FeatureFlaggingSource:build_time,"
              + "datadog.trace.api.InstrumenterConfig:build_time,"
              + "datadog.trace.api.Functions:build_time,"
              + "datadog.trace.api.Functions$NewInstance:build_time,"
              + "datadog.trace.api.GenericClassValue:build_time,"
              + "datadog.trace.api.GlobalTracer:build_time,"
              + "datadog.trace.api.GlobalTracer$1:build_time,"
              + "datadog.trace.api.IdGenerationStrategy:build_time,"
              + "datadog.trace.api.MethodFilterConfigParser:build_time,"
              + "datadog.trace.api.WithGlobalTracer:build_time,"
              + "datadog.trace.api.ProductActivation:build_time,"
              + "datadog.trace.api.PropagationStyle:build_time,"
              + "datadog.trace.api.ResolverCacheConfig$1:build_time,"
              + "datadog.trace.api.ResolverCacheConfig$2:build_time,"
              + "datadog.trace.api.ResolverCacheConfig$3:build_time,"
              + "datadog.trace.api.ResolverCacheConfig$4:build_time,"
              + "datadog.trace.api.ResolverCacheConfig$5:build_time,"
              + "datadog.trace.api.TracePropagationStyle:build_time,"
              + "datadog.trace.api.TracePropagationBehaviorExtract:build_time,"
              + "datadog.trace.api.telemetry.ConfigInversionMetricCollectorProvider:rerun,"
              + "datadog.trace.api.telemetry.ConfigInversionMetricCollectorImpl:build_time,"
              + "datadog.trace.api.telemetry.ConfigInversionMetricCollectorImpl$ConfigInversionMetric:build_time,"
              + "datadog.trace.api.telemetry.NoOpConfigInversionMetricCollector:build_time,"
              + "datadog.trace.api.telemetry.OtelEnvMetricCollectorImpl:build_time,"
              + "datadog.trace.api.telemetry.OtelSpiCollector:build_time,"
              + "datadog.trace.api.profiling.ProfilingEnablement:build_time,"
              + "datadog.trace.bootstrap.config.provider.ConfigConverter:build_time,"
              + "datadog.trace.bootstrap.config.provider.ConfigConverter$ValueOfLookup:build_time,"
              + "datadog.trace.bootstrap.config.provider.ConfigProvider:build_time,"
              + "datadog.trace.bootstrap.config.provider.ConfigProvider$Singleton:build_time,"
              + "datadog.trace.bootstrap.config.provider.DefaultConfigSources:rerun,"
              + "datadog.trace.bootstrap.config.provider.DefaultConfigSources$StableConfigAdapter:rerun,"
              + "datadog.trace.bootstrap.config.provider.EnvironmentConfigSource:build_time,"
              + "datadog.trace.bootstrap.config.provider.OtelEnvironmentConfigSource:build_time,"
              + "datadog.trace.bootstrap.config.provider.Slf4jConfigDiagnostics:rerun,"
              + "datadog.trace.bootstrap.config.provider.SystemPropertiesConfigSource:build_time,"
              + "datadog.trace.bootstrap.config.provider.StableConfigSource:build_time,"
              + "datadog.trace.bootstrap.config.provider.StableConfigSource$StableConfig:build_time,"
              + "datadog.trace.bootstrap.config.provider.civisibility.CiEnvironmentVariables:rerun,"
              + "datadog.trace.bootstrap.Agent:build_time,"
              + "datadog.trace.bootstrap.BootstrapProxy:build_time,"
              + "datadog.trace.bootstrap.CallDepthThreadLocalMap:build_time,"
              + "datadog.trace.bootstrap.CallDepthThreadLocalMap$ThreadLocalDepth:build_time,"
              + "datadog.trace.bootstrap.ContextStore$Factory:build_time,"
              + "datadog.trace.bootstrap.DatadogClassLoader:build_time,"
              + "datadog.trace.bootstrap.InstrumentationClassLoader:build_time,"
              + "datadog.trace.bootstrap.benchmark.StaticEventLogger:build_time,"
              + "datadog.trace.bootstrap.blocking.BlockingExceptionHandler:build_time,"
              + "datadog.trace.bootstrap.InstrumentationErrors:build_time,"
              + "datadog.trace.bootstrap.instrumentation.api.AgentTracer$LegacyContextManager:build_time,"
              + "datadog.trace.bootstrap.instrumentation.api.InternalContextKeys:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.AsyncResultExtensions$CompletableAsyncResultExtension:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.AsyncResultExtensions$1:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.AsyncResultExtensions:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.ConcurrentState:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.ExcludeFilter:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.ExcludeFilter$ExcludeType:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.QueueTimerHelper:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.QueueTimerHelper$RateLimiterHolder:run_time,"
              + "datadog.trace.bootstrap.instrumentation.java.concurrent.TPEHelper:build_time,"
              + "datadog.trace.bootstrap.instrumentation.java.module.JpmsHelper:build_time,"
              + "datadog.trace.bootstrap.instrumentation.jfr.exceptions.ExceptionCountEvent:build_time,"
              + "datadog.trace.bootstrap.instrumentation.jfr.exceptions.ExceptionSampleEvent:build_time,"
              + "datadog.trace.bootstrap.instrumentation.jfr.backpressure.BackpressureSampleEvent:build_time,"
              + "datadog.trace.bootstrap.instrumentation.jfr.directallocation.DirectAllocationTotalEvent:build_time,"
              + "datadog.trace.config.inversion.ConfigHelper:rerun,"
              + "datadog.trace.config.inversion.ConfigHelper$StrictnessPolicy:rerun,"
              + "datadog.trace.config.inversion.GeneratedSupportedConfigurations:build_time,"
              + "datadog.trace.config.inversion.SupportedConfiguration:build_time,"
              + "datadog.trace.instrumentation.guava10.GuavaAsyncResultExtension:build_time,"
              + "datadog.trace.instrumentation.reactivestreams.ReactiveStreamsAsyncResultExtension:build_time,"
              + "datadog.trace.instrumentation.reactor.core.ReactorAsyncResultExtension:build_time,"
              + "datadog.trace.instrumentation.rxjava2.RxJavaAsyncResultExtension:build_time,"
              + "datadog.trace.instrumentation.rxjava3.RxJavaAsyncResultExtension:build_time,"
              + "datadog.trace.logging.ddlogger.DDLogger:build_time,"
              + "datadog.trace.logging.ddlogger.DDLoggerFactory:build_time,"
              + "datadog.trace.logging.ddlogger.DDLoggerFactory$HelperWrapper:build_time,"
              + "datadog.trace.logging.LoggingSettingsDescription:build_time,"
              + "datadog.trace.logging.simplelogger.SLCompatFactory:build_time,"
              + "datadog.trace.logging.simplelogger.SLCompatHelper:build_time,"
              + "datadog.trace.logging.simplelogger.SLCompatSettings:build_time,"
              + "datadog.trace.logging.simplelogger.SLCompatSettings$NewDTFormatter:build_time,"
              + "datadog.trace.logging.LogLevel:build_time,"
              + "datadog.trace.logging.LogReporter:build_time,"
              + "datadog.trace.logging.PrintStreamWrapper:build_time,"
              + "datadog.trace.util.CollectionUtils:build_time,"
              + "datadog.trace.util.TempLocationManager$SingletonHolder:run_time,"
              + "datadog.slf4j.helpers.NOPLoggerFactory:build_time,"
              + "datadog.slf4j.helpers.SubstituteLoggerFactory:build_time,"
              + "datadog.slf4j.impl.StaticLoggerBinder:build_time,"
              + "datadog.slf4j.LoggerFactory:build_time,"
              + "net.bytebuddy:build_time,"
              + "com.sun.proxy:build_time,"
              + "jnr.enxio.channels:run_time,"
              + "jnr.unixsocket:run_time";
      if (InstrumenterConfig.get().isProfilingEnabled()) {
        // Specific GraalVM versions have different flags for enabling JFR
        // We don't want to drag in internal-api via Platform class, so we just read the system
        // property directly
        String version = SystemProperties.getOrDefault("java.specification.version", "");
        if (version.startsWith("17")) {
          args[oldLength++] = "-H:EnableMonitoringFeatures=jfr";
        } else {
          args[oldLength++] = "-H:EnableMonitoringFeatures@user+api=jfr";
        }
      }
    }
  }

  public static class ExtractedArgsAdvice {
    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void onExit(@Advice.Return List<String> expandedArgs) {
      // GraalVM 22.x supports arg files, so repeat image name check after expansion
      for (int i = 0; i < expandedArgs.size(); i++) {
        if (expandedArgs.get(i).startsWith("-H:Name=")) {
          String name = expandedArgs.get(i).substring(8);
          CapturedEnvironment.get().getProperties().put(SERVICE_NAME, name);
          break;
        }
      }
    }
  }
}
