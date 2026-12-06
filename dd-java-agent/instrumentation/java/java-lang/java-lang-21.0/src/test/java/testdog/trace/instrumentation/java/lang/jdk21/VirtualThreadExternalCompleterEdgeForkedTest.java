package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An uninstrumented library that completes a pending future from a virtual thread of its own gets
 * that thread named on the edge into the stage, as one from a platform thread does. Forked: the CPA
 * engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class VirtualThreadExternalCompleterEdgeForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();

  @BeforeAll
  static void installCpaTracer() {
    tracer.close();
    writer = new ListWriter();
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .strictTraceWrites(true)
            .profilingContextIntegration(PROFILING)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;
  }

  @BeforeEach
  void reset() {
    PROFILING.reset();
  }

  @Test
  void untracedVirtualThreadCompletingAPromiseIsNamedOnTheEdgeIntoTheStage() throws Exception {
    CompletableFuture<String> promise = new CompletableFuture<>();
    Thread library =
        Thread.ofVirtual()
            .name("ext-lib-virtual")
            .unstarted(() -> {
              try {
                Thread.sleep(50);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              promise.complete("v");
            });

    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      CompletableFuture<Integer> stage = promise.thenApply(String::length);
      // started under no trace, as a library's own thread is: no task of the trace
      try (ContextScope untraced = Context.root().attach()) {
        library.start();
      }
      assertEquals(1, stage.get(10, TimeUnit.SECONDS));
    }
    library.join(Duration.ofSeconds(10));
    root.finish();

    // task 2 is the stage
    List<CpaRecorder.CompleterEdge> edges = PROFILING.completerEdgesInto(2);
    assertEquals(1, edges.size(), "one edge names a completer: " + edges);
    assertEquals(0, edges.get(0).from(), "from the external source: " + edges);
    assertEquals("ext-lib-virtual", edges.get(0).thread(), edges.toString());
    assertTrue(edges.get(0).virtual(), "the virtual thread called the sink: " + edges);
  }
}
