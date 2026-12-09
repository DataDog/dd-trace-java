package com.datadog.profiling.ddprof;

import static datadog.trace.api.profiling.DatadogProfilerConfig.DATADOG_PROFILER_CONFIG_DESC;
import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;

import datadog.context.Context;
import datadog.trace.api.EndpointTracker;
import datadog.trace.api.GlobalConfig;
import datadog.trace.api.Stateful;
import datadog.trace.api.profiling.DatadogProfilerConfig;
import datadog.trace.api.profiling.ProfilingConfig;
import datadog.trace.api.profiling.ProfilingContextAttribute;
import datadog.trace.api.profiling.ProfilingScope;
import datadog.trace.api.profiling.Timing;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.ProfilerContext;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;

/**
 * This class must be installed early to be able to see all scope initialisations, which means it
 * must not be modified to depend on JFR, so that it can be installed before tracing starts.
 */
public class DatadogProfilingIntegration implements ProfilingContextIntegration {

  private static final ProfilingConfig PROFILING_CONFIG = GlobalConfig.load(PROFILING_CONFIG_DESC);
  private static final DatadogProfilerConfig DDPROF_CONFIG =
      GlobalConfig.load(DATADOG_PROFILER_CONFIG_DESC);
  private static final DatadogProfiler DDPROF =
      DatadogProfiler.newInstance(PROFILING_CONFIG, DDPROF_CONFIG, ConfigProvider.getInstance());
  private static final int SPAN_NAME_INDEX = DDPROF.operationNameOffset();
  private static final int RESOURCE_NAME_INDEX = DDPROF.resourceNameOffset();
  private static final boolean WALLCLOCK_ENABLED =
      com.datadog.profiling.ddprof.DatadogProfilerConfig.isWallClockProfilerEnabled(
          PROFILING_CONFIG, DDPROF_CONFIG, ConfigProvider.getInstance());

  private static final boolean IS_ENDPOINT_COLLECTION_ENABLED =
      PROFILING_CONFIG.endpointCollectionEnabled();

  // don't use Config because it may use ThreadPoolExecutor to initialize itself
  private static final boolean IS_PROFILING_QUEUEING_TIME_ENABLED =
      PROFILING_CONFIG.queueingTimeEnabled();

  private final Stateful contextManager =
      new Stateful() {
        @Override
        public void close() {
          // clearTraceContext wipes all custom slots (incl. operation/resource) and reapplies
          // app-managed context, so no separate clearContextValue calls are needed.
          DDPROF.clearTraceContext();
        }

        @Override
        public void activate(Object context) {
          if (context instanceof ProfilerContext) {
            ProfilerContext profilerContext = (ProfilerContext) context;
            // One native call: trace/span context + operation and resource attributes, then
            // reapply of app-managed context (setTraceContext resets custom slots).
            DDPROF.setTraceContext(
                profilerContext.getRootSpanId(),
                profilerContext.getSpanId(),
                profilerContext.getTraceIdHigh(),
                profilerContext.getTraceIdLow(),
                SPAN_NAME_INDEX,
                profilerContext.getOperationName(),
                RESOURCE_NAME_INDEX,
                profilerContext.getResourceName());
          }
        }
      };

  @Override
  public Stateful newScopeState(ProfilerContext profilerContext) {
    return contextManager;
  }

  @Override
  public void onAttach() {
    if (WALLCLOCK_ENABLED) {
      DDPROF.addThread();
    }
  }

  @Override
  public void onDetach() {
    if (WALLCLOCK_ENABLED) {
      DDPROF.removeThread();
    }
  }

  @Override
  public String name() {
    return "ddprof";
  }

  /** Rebinds ddprof's carrier-thread context to the span contained in {@code context}. */
  @Override
  public void setContext(Context context) {
    AgentSpan span = AgentSpan.fromContext(context);
    if (span != null) {
      contextManager.activate(span.spanContext());
    } else {
      clearContext();
    }
  }

  @Override
  public boolean isThreadContextBindingRequired() {
    return true;
  }

  private void clearContext() {
    contextManager.close();
  }

  @Override
  public ProfilingContextAttribute createContextAttribute(String attribute) {
    return new DatadogProfilerContextSetter(attribute, DDPROF);
  }

  @Override
  public ProfilingScope newScope() {
    return new DatadogProfilingScope(DDPROF);
  }

  /**
   * Endpoints are skipped while no recording is running, e.g. while remote config keeps the
   * profiler armed but idle: they label the samples of the recording, and there are none.
   */
  @Override
  public void onRootSpanFinished(AgentSpan rootSpan, EndpointTracker tracker) {
    if (IS_ENDPOINT_COLLECTION_ENABLED && rootSpan != null && DatadogProfiler.isRecordingActive()) {
      CharSequence resourceName = rootSpan.getResourceName();
      CharSequence operationName = rootSpan.getOperationName();
      if (resourceName != null && operationName != null) {
        DDPROF.recordTraceRoot(
            rootSpan.getSpanId(), resourceName.toString(), operationName.toString());
      }
    }
  }

  @Override
  public EndpointTracker onRootSpanStarted(AgentSpan rootSpan) {
    return NoOpEndpointTracker.INSTANCE;
  }

  /**
   * Queue timing is skipped while no recording is running, e.g. while remote config keeps the
   * profiler armed but idle, so that queued tasks don't pay for a tracker whose event would go
   * nowhere. Tasks queued before a recording starts aren't timed.
   */
  @Override
  public Timing start(TimerType type) {
    if (IS_PROFILING_QUEUEING_TIME_ENABLED
        && type == TimerType.QUEUEING
        && DatadogProfiler.isRecordingActive()) {
      return DDPROF.newQueueTimeTracker();
    }
    return Timing.NoOp.INSTANCE;
  }

  /**
   * This implementation is actually stateless, so we don't actually need a tracker object, but
   * we'll create a singleton to avoid returning null and risking NPEs elsewhere.
   */
  private static final class NoOpEndpointTracker implements EndpointTracker {

    public static final NoOpEndpointTracker INSTANCE = new NoOpEndpointTracker();

    @Override
    public void endpointWritten(AgentSpan span) {}
  }
}
