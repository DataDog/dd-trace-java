package com.datadog.profiling.agent;

import static datadog.trace.api.profiling.ProfilingConfig.PROFILING_CONFIG_DESC;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datadoghq.profiler.OTelContext;
import datadog.config.test.TestConfigs;
import datadog.libs.ddprof.DdprofLibraryLoader;
import datadog.trace.api.Config;
import datadog.trace.api.profiling.ProfilingConfig;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/**
 * Tests {@link ProcessContext#register(ProfilingConfig)}, the entry point that publishes the
 * process context attributes to the ddprof native {@link OTelContext}.
 *
 * <p>This method has two independent callers: {@code ProfilingAgent.run()} (the historical caller,
 * only reachable when profiling is enabled) and {@code Agent.createProfilingContextIntegration()},
 * which now invokes it reflectively whenever OTel context exposure is enabled - including the
 * AppSec-only, profiling-disabled case where {@code ProfilingAgent.run()} never executes. The
 * signature {@code register(ProfilingConfig)} is pinned by a GraalVM {@code @Substitute} and by
 * that reflective lookup, so it must not change.
 */
class ProcessContextTest {

  @Test
  void testRegisterSetsProcessContextValues() {
    ProfilingConfig profiling =
        TestConfigs.create(
            PROFILING_CONFIG_DESC,
            "DD_PROFILING_EXPERIMENTAL_PROCESS_CONTEXT_ENABLED",
            "true",
            "DD_PROFILING_CONTEXT_ATTRIBUTES",
            "http.route,db.system",
            "DD_PROFILING_CONTEXT_ATTRIBUTES_SPAN_NAME_ENABLED",
            "false");

    Config config = mock(Config.class);
    when(config.getEnv()).thenReturn("test-env");
    when(config.getHostName()).thenReturn("test-host");
    when(config.getRuntimeId()).thenReturn("test-runtime-id");
    when(config.getServiceName()).thenReturn("test-service");
    when(config.getRuntimeVersion()).thenReturn("test-runtime-version");
    when(config.getVersion()).thenReturn("test-version");

    OTelContext otelContext = mock(OTelContext.class);
    DdprofLibraryLoader.OTelContextHolder holder =
        mock(DdprofLibraryLoader.OTelContextHolder.class);
    when(holder.getReasonNotLoaded()).thenReturn(null);
    when(holder.getComponent()).thenReturn(otelContext);

    try (MockedStatic<Config> configMock = mockStatic(Config.class);
        MockedStatic<DdprofLibraryLoader> ddprofMock = mockStatic(DdprofLibraryLoader.class)) {

      configMock.when(Config::get).thenReturn(config);
      ddprofMock.when(DdprofLibraryLoader::otelContext).thenReturn(holder);

      ProcessContext.register(profiling);

      verify(otelContext)
          .initializeAllContext(
              eq("test-env"),
              eq("test-host"),
              eq("test-runtime-id"),
              eq("test-service"),
              eq("test-runtime-version"),
              eq("test-version"),
              aryEq(new HashSet<>(asList("http.route", "db.system")).toArray(new String[0])));
    }
  }

  @Test
  void testRegisterSkipsWhenDisabled() {
    ProfilingConfig profiling =
        TestConfigs.create(
            PROFILING_CONFIG_DESC, "DD_PROFILING_EXPERIMENTAL_PROCESS_CONTEXT_ENABLED", "false");

    DdprofLibraryLoader.OTelContextHolder holder =
        mock(DdprofLibraryLoader.OTelContextHolder.class);

    try (MockedStatic<DdprofLibraryLoader> ddprofMock = mockStatic(DdprofLibraryLoader.class)) {
      ddprofMock.when(DdprofLibraryLoader::otelContext).thenReturn(holder);

      ProcessContext.register(profiling);

      verify(holder, org.mockito.Mockito.never()).getReasonNotLoaded();
      verify(holder, org.mockito.Mockito.never()).getComponent();
    }
  }

  @Test
  void testEnabledByDefault() {
    assertTrue(TestConfigs.create(PROFILING_CONFIG_DESC).processContextEnabled());
  }

  /**
   * Covers the call path introduced for AppSec-only deployments: {@code
   * Agent.createProfilingContextIntegration()} reflectively calls {@code register(ProfilingConfig)}
   * when OTel context exposure is enabled, even though {@code profiling.enabled} is {@code false}
   * and {@code ProfilingAgent.run()} is therefore never executed.
   *
   * <p>The process context gate is {@code profiling.process.context.enabled} alone: {@code
   * register} never reads {@code Config#isProfilingEnabled()}, so it is already profiling-agnostic.
   * This test pins that property by stubbing {@code isProfilingEnabled()} to {@code false} and
   * asserting the native context is still fully initialized, so a future change that made process
   * context depend on the profiler being enabled would break the new caller here rather than
   * silently in production.
   */
  @Test
  void testRegisterWorksIndependentlyOfProfilingEnabledState() {
    ProfilingConfig profiling =
        TestConfigs.create(
            PROFILING_CONFIG_DESC,
            "DD_PROFILING_EXPERIMENTAL_PROCESS_CONTEXT_ENABLED",
            "true",
            "DD_PROFILING_CONTEXT_ATTRIBUTES",
            "http.route",
            "DD_PROFILING_CONTEXT_ATTRIBUTES_SPAN_NAME_ENABLED",
            "false");

    Config config = mock(Config.class);
    when(config.isProfilingEnabled()).thenReturn(false);
    when(config.getEnv()).thenReturn("appsec-env");
    when(config.getHostName()).thenReturn("appsec-host");
    when(config.getRuntimeId()).thenReturn("appsec-runtime-id");
    when(config.getServiceName()).thenReturn("appsec-service");
    when(config.getRuntimeVersion()).thenReturn("appsec-runtime-version");
    when(config.getVersion()).thenReturn("appsec-version");

    OTelContext otelContext = mock(OTelContext.class);
    DdprofLibraryLoader.OTelContextHolder holder =
        mock(DdprofLibraryLoader.OTelContextHolder.class);
    when(holder.getReasonNotLoaded()).thenReturn(null);
    when(holder.getComponent()).thenReturn(otelContext);

    try (MockedStatic<Config> configMock = mockStatic(Config.class);
        MockedStatic<DdprofLibraryLoader> ddprofMock = mockStatic(DdprofLibraryLoader.class)) {

      configMock.when(Config::get).thenReturn(config);
      ddprofMock.when(DdprofLibraryLoader::otelContext).thenReturn(holder);

      ProcessContext.register(profiling);

      verify(otelContext)
          .initializeAllContext(
              eq("appsec-env"),
              eq("appsec-host"),
              eq("appsec-runtime-id"),
              eq("appsec-service"),
              eq("appsec-runtime-version"),
              eq("appsec-version"),
              aryEq(new String[] {"http.route"}));
    }
  }

  /**
   * The reflective call site in {@code Agent.createProfilingContextIntegration()} looks up {@code
   * register} by the exact signature {@code register(ProfilingConfig)} and is unable to fail at
   * compile time if that signature changes. The same signature is pinned by a GraalVM
   * {@code @Substitute}. This test fails fast if the method is renamed or its parameter type
   * changes.
   */
  @Test
  void testRegisterSignatureIsStableForReflectiveLookup() throws NoSuchMethodException {
    Method register = ProcessContext.class.getMethod("register", ProfilingConfig.class);

    assertTrue(Modifier.isStatic(register.getModifiers()));
    assertTrue(Modifier.isPublic(register.getModifiers()));
  }

  @Test
  void testRegisterHandlesLibraryLoadFailure() {
    ProfilingConfig profiling =
        TestConfigs.create(
            PROFILING_CONFIG_DESC, "DD_PROFILING_EXPERIMENTAL_PROCESS_CONTEXT_ENABLED", "true");

    Throwable loadError = new RuntimeException("Library load failed");
    DdprofLibraryLoader.OTelContextHolder holder =
        mock(DdprofLibraryLoader.OTelContextHolder.class);
    when(holder.getReasonNotLoaded()).thenReturn(loadError);

    try (MockedStatic<DdprofLibraryLoader> ddprofMock = mockStatic(DdprofLibraryLoader.class)) {
      ddprofMock.when(DdprofLibraryLoader::otelContext).thenReturn(holder);

      ProcessContext.register(profiling);

      verify(holder).getReasonNotLoaded();
      verify(holder, org.mockito.Mockito.never()).getComponent();
    }
  }
}
