package datadog.trace.instrumentation.kafka_streams;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.instrumentation.kafka_common.StreamsPollPhase;
import net.bytebuddy.asm.Advice;

/**
 * Keeps the kafka-clients instrumentation from tracing the records that a Kafka Streams thread
 * reads in its poll phase. See {@link StreamsPollPhase}.
 */
@AutoService(InstrumenterModule.class)
public class KafkaStreamThreadInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType,
    Instrumenter.HasMethodAdvice
{
  public KafkaStreamThreadInstrumentation() {
    super("kafka", "kafka-streams");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.kafka.streams.processor.internals.StreamThread";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {"datadog.trace.instrumentation.kafka_common.StreamsPollPhase"};
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // From Kafka Streams 3.0 on, pollPhase reads every polled record to find the last offset of
    // each partition, before it hands the records to the tasks
    transformer.applyAdvice(
        isMethod().and(named("pollPhase")).and(takesArguments(0)),
        KafkaStreamThreadInstrumentation.class.getName() + "$PollPhaseAdvice"
    );
  }

  public static class PollPhaseAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void enter() {
      StreamsPollPhase.enter();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit() {
      StreamsPollPhase.exit();
    }
  }
}
