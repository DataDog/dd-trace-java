package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.TracerConfig.SCOPE_DEPTH_LIMIT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextContinuation;
import datadog.context.ContextKey;
import datadog.context.ContextManager;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.api.Stateful;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import java.util.Properties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Exercises production provider locking without the context testing extension. */
class ContextManagerInstallerForkedTest {
  private static final ContextKey<String> KEY = ContextKey.named("manager-lifecycle");
  private static final ProfilingContextIntegration PROFILING =
      mock(ProfilingContextIntegration.class);

  @BeforeAll
  static void install() {
    Properties properties = new Properties();
    properties.setProperty(SCOPE_DEPTH_LIMIT, "3");
    when(PROFILING.newScopeState(any())).thenReturn(Stateful.DEFAULT);
    ContextManagerInstaller.install(Config.get(properties), PROFILING);
  }

  @AfterEach
  void resetTracer() {
    AgentTracer.forceRegister(AgentTracer.NOOP_TRACER);
    assertSame(Context.root(), Context.current());
  }

  @Test
  void contextsWorkWithoutATracer() {
    assertFalse(AgentTracer.isRegistered());
    assertInstanceOf(ContinuableScopeManager.class, ContextManagerInstaller.legacyScopeManager());
    Context context = Context.root().with(KEY, "before-tracer");
    try (ContextScope ignored = context.attach()) {
      assertSame(context, Context.current());
      ContextContinuation continuation = context.capture();
      try (ContextScope resumed = continuation.resume()) {
        assertSame(context, Context.current());
      }
    }
  }

  @Test
  void tracerConstructionReplacementAndClosePreserveContextAndFlags() {
    ContextManager manager = ContextManagerInstaller.legacyScopeManager();
    Context context = Context.root().with(KEY, "shared");
    try (ContextScope ignored = context.attach()) {
      Context.setCaptureEnabled(false);
      CoreTracer first = CoreTracer.builder().writer(new ListWriter()).build();
      CoreTracer second = CoreTracer.builder().writer(new ListWriter()).build();
      try {
        assertSame(context, Context.current());
        AgentTracer.forceRegister(first);
        assertSame(context, Context.current());
        AgentTracer.forceRegister(second);
        first.close();
        assertSame(context, Context.current());
        assertFalse(Context.isCaptureEnabled());
        AgentTracer.forceRegister(AgentTracer.NOOP_TRACER);
        assertSame(context, Context.current());
      } finally {
        second.close();
      }
      assertSame(manager, ContextManagerInstaller.legacyScopeManager());
      assertFalse(Context.isCaptureEnabled());
    }
    assertTrue(Context.isCaptureEnabled());
  }

  @Test
  void implicitParentAndContinuationKeepTheirTraceAcrossTracerReplacement() throws Exception {
    ListWriter firstWriter = new ListWriter();
    ListWriter secondWriter = new ListWriter();
    CoreTracer first = CoreTracer.builder().writer(firstWriter).build();
    CoreTracer second = CoreTracer.builder().writer(secondWriter).build();
    try {
      AgentTracer.forceRegister(first);
      AgentSpan parent = first.buildSpan("test", "parent").start();
      ContextContinuation continuation;
      try (ContextScope ignored = parent.attachWithContext()) {
        continuation = Context.current().capture();
      }
      parent.finish();
      assertTrue(firstWriter.isEmpty());
      AgentTracer.forceRegister(second);
      try (ContextScope ignored = continuation.resume()) {
        assertSame(parent, AgentSpan.current());
        datadog.trace.core.DDSpan child =
            (datadog.trace.core.DDSpan) second.buildSpan("test", "child").start();
        assertEquals(parent.getSpanId(), child.getParentId());
        assertSame(
            parent.spanContext().getTraceCollector(), child.spanContext().getTraceCollector());
        child.finish();
      }
      firstWriter.waitForTraces(1);
      assertEquals(2, firstWriter.get(0).size());
      assertTrue(secondWriter.isEmpty());
    } finally {
      first.close();
      second.close();
    }
  }

  @Test
  void repeatedInstallationPreservesTheManagerAndItsConfiguration() {
    clearInvocations(PROFILING);
    ContextManager manager = ContextManagerInstaller.legacyScopeManager();
    Properties properties = new Properties();
    properties.setProperty(SCOPE_DEPTH_LIMIT, "1");
    ProfilingContextIntegration replacement = mock(ProfilingContextIntegration.class);
    ContextManagerInstaller.install(Config.get(properties), replacement);
    assertSame(manager, ContextManagerInstaller.legacyScopeManager());
    try (ContextScope first = Context.root().with(KEY, "first").attach();
        ContextScope second = Context.root().with(KEY, "second").attach();
        ContextScope third = Context.root().with(KEY, "third").attach();
        ContextScope overflow = Context.root().with(KEY, "overflow").attach()) {
      assertEquals("third", Context.current().get(KEY));
    }
    verify(PROFILING).onAttach();
    verifyNoInteractions(replacement);
    assertFalse(ContextManager.allowTesting());
    assertSame(manager, ContextManagerInstaller.legacyScopeManager());
  }
}
