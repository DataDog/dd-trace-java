import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.test.CpaEdgeRecorder;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.instrumentation.kafka_clients38.KafkaProducerCallback;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.clients.producer.internals.FutureRecordMetadata;
import org.apache.kafka.clients.producer.internals.ProduceRequestResult;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.utils.Time;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A task blocked on a producer future that no call of a sampled trace sent links to 0: the
 * producer's network thread is outside the trace. The user callback of a send runs in the task of
 * the send's bounded call, as the response delivery of any remote call does. Forked: {@link
 * LogicalTasks#CONFIGURED} is read once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
class KafkaCompletionLogicalTaskForkedTest extends AbstractInstrumentationTest {
  static final int ROOT = 1;
  static final int OUTSIDE = 0;
  static final long WAIT_MILLIS = 120;
  static final CpaEdgeRecorder CPA = new CpaEdgeRecorder();

  @BeforeAll
  static void installCpaTracer() {
    tracer.close();
    writer = new ListWriter();
    CoreTracer coreTracer =
        CoreTracer.builder()
            .writer(writer)
            .idGenerationStrategy(IdGenerationStrategy.fromName("SEQUENTIAL"))
            .strictTraceWrites(true)
            .profilingContextIntegration(CPA)
            .build();
    TracerInstaller.forceInstallGlobalTracer(coreTracer);
    tracer = coreTracer;
  }

  @BeforeEach
  void start() {
    assertTrue(LogicalTasks.CONFIGURED);
    CPA.reset();
  }

  @Test
  void getOfAProducerFutureNoCallSentLinksFromZero() throws Exception {
    ProduceRequestResult result = new ProduceRequestResult(new TopicPartition("cpa-topic", 0));
    FutureRecordMetadata future = new FutureRecordMetadata(result, 0, -1L, 0, 0, Time.SYSTEM);

    underRoot(() -> {
      Thread network =
          new Thread(() -> {
            sleep(WAIT_MILLIS);
            result.set(0L, -1L, null);
            result.done();
          });
      network.start();
      future.get();
      network.join();
    });

    assertEquals(Collections.singletonList(OUTSIDE), CPA.edgesInto(ROOT, COMPLETE), CPA.describe());
  }

  @Test
  void callbackOfASendRunsInTheTaskOfItsBoundedCall() throws Exception {
    AtomicReference<LogicalTask> inCallback = new AtomicReference<>();
    CountDownLatch delivered = new CountDownLatch(1);

    underRoot(() -> {
      AgentSpan parent = tracer.activeSpan();
      AgentSpan send = startSpan("kafka", "kafka.produce");
      LogicalTasks.forkClientCall(send, LogicalTasks.boundedCallType("java-kafka", null));
      KafkaProducerCallback callback =
          new KafkaProducerCallback(
              (metadata, exception) -> {
                inCallback.set(LogicalTasks.currentTask());
                delivered.countDown();
              },
              parent,
              send,
              "cluster");
      Thread sender =
          new Thread(() ->
              callback.onCompletion(
                  new RecordMetadata(new TopicPartition("cpa-topic", 0), 0L, 0, 0L, 0, 0), null));
      sender.start();
      assertTrue(delivered.await(10, SECONDS), "the callback ran");
      sender.join();
    });

    LogicalTask task = inCallback.get();
    assertNotNull(task, "the callback ran in a task");
    assertTrue(task.isRemoteCall(), "the callback is the delivery of the call: " + task);
    assertTrue(task.id() != ROOT, "not the root: " + CPA.describe());
  }

  // ---- helpers

  interface Body {
    void run() throws Exception;
  }

  private static void underRoot(Body body) throws Exception {
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      body.run();
    }
    root.finish();
    CPA.awaitQuiet();
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
