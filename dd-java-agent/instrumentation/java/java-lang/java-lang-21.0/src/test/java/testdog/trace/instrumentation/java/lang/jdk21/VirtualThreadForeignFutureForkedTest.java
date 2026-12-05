package testdog.trace.instrumentation.java.lang.jdk21;

import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_ENABLED;
import static datadog.trace.api.config.ProfilingConfig.PROFILING_CPA_SAMPLE_RATE;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.LogicalTaskSink.COMPLETE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.agent.tooling.TracerInstaller;
import datadog.trace.api.IdGenerationStrategy;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.LogicalTask;
import datadog.trace.bootstrap.instrumentation.api.LogicalTasks;
import datadog.trace.common.writer.ListWriter;
import datadog.trace.core.CoreTracer;
import datadog.trace.instrumentation.kafka_clients38.KafkaProducerCallback;
import datadog.trace.test.junit.utils.config.WithConfig;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
 * A virtual thread blocked on a Guava future, a Netty promise or a Kafka producer future links to 0
 * when the completer is outside the trace, and the callback of a send issued on a virtual thread
 * runs in the task of the send's call. Forked: the CPA engine is configured once per JVM.
 */
@WithConfig(key = PROFILING_CPA_ENABLED, value = "true")
@WithConfig(key = PROFILING_CPA_SAMPLE_RATE, value = "1")
@WithConfig(key = "integration.netty-promise.enabled", value = "true")
class VirtualThreadForeignFutureForkedTest extends AbstractInstrumentationTest {
  private static final CpaRecorder PROFILING = new CpaRecorder();
  private static final long WAIT_MILLIS = 120;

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
    assertTrue(LogicalTasks.CONFIGURED);
    PROFILING.reset();
  }

  @Test
  void getOfAGuavaFutureCompletedOutsideTheTraceLinksTheVirtualThreadFromZero() throws Exception {
    SettableFuture<String> future = SettableFuture.create();

    int task =
        inVirtualThread(() -> {
          completeLater(() -> future.set("done"));
          future.get();
        });

    assertEquals(List.of(0), completersOf(task), PROFILING.segments().toString());
  }

  @Test
  void awaitOfANettyPromiseCompletedOutsideTheTraceLinksTheVirtualThreadFromZero()
      throws Exception {
    Promise<String> promise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);

    int task =
        inVirtualThread(() -> {
          completeLater(() -> promise.setSuccess("done"));
          promise.awaitUninterruptibly();
        });

    assertEquals(List.of(0), completersOf(task), PROFILING.segments().toString());
  }

  @Test
  void getOfAProducerFutureNoCallSentLinksTheVirtualThreadFromZero() throws Exception {
    ProduceRequestResult result = new ProduceRequestResult(new TopicPartition("cpa-topic", 0));
    FutureRecordMetadata future = new FutureRecordMetadata(result, 0, -1L, 0, 0, Time.SYSTEM);

    int task =
        inVirtualThread(() -> {
          completeLater(() -> {
            result.set(0L, -1L, null);
            result.done();
          });
          future.get();
        });

    assertEquals(List.of(0), completersOf(task), PROFILING.segments().toString());
  }

  @Test
  void callbackOfASendIssuedOnAVirtualThreadRunsInTheTaskOfItsCall() throws Exception {
    AtomicReference<LogicalTask> inCallback = new AtomicReference<>();
    CountDownLatch delivered = new CountDownLatch(1);

    inVirtualThread(() -> {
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
      Thread.ofPlatform()
          .start(() ->
              callback.onCompletion(
                  new RecordMetadata(new TopicPartition("cpa-topic", 0), 0L, 0, 0L, 0, 0), null));
      assertTrue(delivered.await(10, TimeUnit.SECONDS), "the callback ran");
    });

    assertNotNull(inCallback.get(), "the callback ran in a task");
    assertTrue(inCallback.get().isRemoteCall(), "the delivery of the call: " + inCallback.get());
  }

  // ---- helpers

  interface Body {
    void run() throws Exception;
  }

  /** The sources of the COMPLETE edges into {@code task}. */
  private static List<Integer> completersOf(int task) {
    return PROFILING.edgesInto(task, COMPLETE).stream().map(e -> e.from()).toList();
  }

  /** Runs {@code body} on a virtual thread of a sampled root and returns the id of its task. */
  private static int inVirtualThread(Body body) throws Exception {
    AtomicInteger task = new AtomicInteger();
    AgentSpan root = startSpan("test", "root.op");
    try (ContextScope ignored = activateSpan(root)) {
      Thread thread =
          Thread.ofVirtual()
              .start(() -> {
                task.set(LogicalTasks.currentTask().id());
                try {
                  body.run();
                } catch (Exception e) {
                  throw new AssertionError(e);
                }
              });
      assertTrue(thread.join(Duration.ofSeconds(10)), "virtual thread did not finish");
    }
    root.finish();
    return task.get();
  }

  /** Completes a future from a plain thread that no instrumentation traces. */
  private static void completeLater(Runnable completion) {
    new Thread(
            () -> {
              try {
                Thread.sleep(WAIT_MILLIS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              completion.run();
            },
            "untraced-completer")
        .start();
  }
}
