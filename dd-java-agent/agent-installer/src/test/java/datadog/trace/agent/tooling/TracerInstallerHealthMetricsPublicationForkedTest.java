package datadog.trace.agent.tooling;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.api.WithGlobalTracer;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.core.monitor.HealthMetrics;
import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LegacyContextTestingExtension.class)
class TracerInstallerHealthMetricsPublicationForkedTest {
  @Test
  void bindsMetricsBeforeEitherTracerRegistryPublishes() throws InterruptedException {
    AtomicReference<Publication> pending = new AtomicReference<>();
    WithGlobalTracer.registerOrExecute(tracer -> pending.get().onPublicRegistration(tracer));
    Context context = Context.root().with(ContextKey.named("metrics-publication"), "value");

    // Exercise both first installation and the test-only replacement path in the same registry.
    for (boolean force : new boolean[] {false, true}) {
      HealthMetrics metrics = mock(HealthMetrics.class);
      CoreTracer tracer =
          CoreTracer.builder().writer(new ListWriter()).healthMetrics(metrics).build();
      Publication publication = new Publication(tracer, AgentTracer.get(), metrics, context);
      pending.set(publication);
      FutureTask<Void> bootstrapReader =
          new FutureTask<>(() -> {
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
        if (force) {
          TracerInstaller.forceInstallGlobalTracer(tracer);
        } else {
          TracerInstaller.installGlobalTracer(tracer);
        }
        await(bootstrapReader);
        verify(metrics, times(2)).onActivateScope();
        verify(metrics, times(2)).onCloseScope();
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
    final Context context;

    Publication(
        CoreTracer tracer, AgentTracer.TracerAPI previous, HealthMetrics metrics, Context context) {
      this.tracer = tracer;
      this.previous = previous;
      this.metrics = metrics;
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
    }

    void attachAndClose() {
      try (ContextScope ignored = context.attach()) {
        assertSame(context, Context.current());
      }
    }
  }

  private static Thread startWorker(FutureTask<Void> task) {
    Thread worker = new Thread(task, "metrics-publication-reader");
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
