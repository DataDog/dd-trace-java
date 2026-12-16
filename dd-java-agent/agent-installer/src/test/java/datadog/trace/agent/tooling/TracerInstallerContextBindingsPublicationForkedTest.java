package datadog.trace.agent.tooling;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.api.Stateful;
import datadog.trace.api.WithGlobalTracer;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.ProfilingContextIntegration;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
class TracerInstallerContextBindingsPublicationForkedTest {
  @Test
  void bindsMetricsAndProfilingBeforeEitherTracerRegistryPublishes() throws InterruptedException {
    AtomicReference<Publication> pending = new AtomicReference<>();
    WithGlobalTracer.registerOrExecute(tracer -> pending.get().onPublicRegistration(tracer));
    Context context =
        Context.root().with(ContextKey.named("context-bindings-publication"), "value");

    // Exercise both first installation and the test-only replacement path in the same registry.
    for (boolean force : new boolean[] {false, true}) {
      HealthMetrics metrics = mock(HealthMetrics.class);
      ProfilingContextIntegration profiling = mock(ProfilingContextIntegration.class);
      Stateful scopeState = mock(Stateful.class);
      when(profiling.newScopeState(any())).thenReturn(scopeState);
      CoreTracer tracer =
          CoreTracer.builder()
              .writer(new ListWriter())
              .healthMetrics(metrics)
              .profilingContextIntegration(profiling)
              .build();
      Publication publication =
          new Publication(tracer, AgentTracer.get(), metrics, profiling, context);
      CountDownLatch stackCreated = new CountDownLatch(1);
      pending.set(publication);
      FutureTask<Void> bootstrapReader =
          new FutureTask<>(() -> {
            // This thread and its empty scope stack both predate the binding/publication.
            assertSame(Context.root(), Context.current());
            stackCreated.countDown();
            long deadline = System.nanoTime() + SECONDS.toNanos(10);
            while (AgentTracer.get() != tracer) {
              if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) {
                throw new AssertionError("Tracer was not published");
              }
              Thread.yield();
            }
            publication.attachAndClose();
            return null;
          });
      Thread reader = startWorker(bootstrapReader);
      try {
        assertTrue(stackCreated.await(10, SECONDS));
        if (force) {
          TracerInstaller.forceInstallGlobalTracer(tracer);
        } else {
          TracerInstaller.installGlobalTracer(tracer);
        }
        await(bootstrapReader);
        verify(metrics, times(2)).onActivateScope();
        verify(metrics, times(2)).onCloseScope();
        verify(profiling, times(2)).onAttach();
        verify(profiling, times(2)).onDetach();
        verify(profiling, times(2)).newScopeState(any());
        verify(scopeState, times(2)).activate(any());
        verify(scopeState, times(2)).close();
      } finally {
        reader.interrupt();
        reader.join(10_000);
        tracer.close();
      }
    }
  }

  private static final class Publication {
    final CoreTracer tracer;
    final AgentTracer.TracerAPI previous;
    final HealthMetrics metrics;
    final ProfilingContextIntegration profiling;
    final Context context;

    Publication(
        CoreTracer tracer,
        AgentTracer.TracerAPI previous,
        HealthMetrics metrics,
        ProfilingContextIntegration profiling,
        Context context) {
      this.tracer = tracer;
      this.previous = previous;
      this.metrics = metrics;
      this.profiling = profiling;
      this.context = context;
    }

    void onPublicRegistration(AgentTracer.TracerAPI published) {
      assertSame(tracer, published);
      assertSame(
          previous, AgentTracer.get(), "public callbacks still precede bootstrap publication");
      FutureTask<Void> callbackReader =
          new FutureTask<>(() -> {
            attachAndClose();
            return null;
          });
      startWorker(callbackReader);
      await(callbackReader);
      verify(metrics).onActivateScope();
      verify(metrics).onCloseScope();
      verify(profiling).onAttach();
      verify(profiling).onDetach();
      verify(profiling).newScopeState(any());
    }

    void attachAndClose() {
      AgentSpan span = tracer.startSpan("test", "publication");
      Context spanContext = context.with(span);
      try (ContextScope ignored = spanContext.attach()) {
        assertSame(spanContext, Context.current());
      } finally {
        span.finish();
      }
    }
  }

  private static Thread startWorker(FutureTask<Void> task) {
    Thread worker = new Thread(task, "context-bindings-publication-reader");
    worker.setDaemon(true);
    worker.start();
    return worker;
  }

  private static void await(FutureTask<Void> task) {
    try {
      task.get(10, SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    } catch (ExecutionException | TimeoutException e) {
      throw new AssertionError(e);
    }
  }
}
