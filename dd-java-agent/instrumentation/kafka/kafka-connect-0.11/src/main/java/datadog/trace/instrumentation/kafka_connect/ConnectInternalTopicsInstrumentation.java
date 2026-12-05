package datadog.trace.instrumentation.kafka_connect;

import static net.bytebuddy.matcher.ElementMatchers.isConstructor;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.instrumentation.kafka_common.ConnectInternalTopics;
import net.bytebuddy.asm.Advice;
import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * Registers the topic of every {@code KafkaBasedLog}, so Data Streams skips checkpoints on it.
 * Connect keeps all its state in these logs: the worker's config, offset and status topics,
 * connector-level offset topics, and the offset-sync and checkpoint logs MirrorMaker 2 reads.
 */
@AutoService(InstrumenterModule.class)
public final class ConnectInternalTopicsInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public ConnectInternalTopicsInstrumentation() {
    super("kafka", "kafka-connect");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.kafka.connect.util.KafkaBasedLog";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {"datadog.trace.instrumentation.kafka_common.ConnectInternalTopics"};
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isConstructor(), ConnectInternalTopicsInstrumentation.class.getName() + "$LogAdvice");
  }

  public static class LogAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    public static void onExit(@Advice.FieldValue("topic") String topic) {
      ConnectInternalTopics.register(topic);
    }

    public static void muzzleCheck(ConsumerRecord record) {
      // Match ConnectWorkerInstrumentation: only Kafka versions with record headers
      record.headers();
    }
  }
}
