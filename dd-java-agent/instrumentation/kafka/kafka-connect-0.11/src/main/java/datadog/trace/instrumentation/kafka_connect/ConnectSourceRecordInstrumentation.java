package datadog.trace.instrumentation.kafka_connect;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import net.bytebuddy.asm.Advice;
import org.apache.kafka.clients.producer.ProducerRecord;

@AutoService(InstrumenterModule.class)
public final class ConnectSourceRecordInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  public ConnectSourceRecordInstrumentation() {
    super("kafka", "kafka-connect");
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "org.apache.kafka.connect.runtime.TransformationChain",
      "org.apache.kafka.connect.runtime.WorkerTask",
      "org.apache.kafka.connect.runtime.WorkerSourceTask",
      "org.apache.kafka.connect.runtime.AbstractWorkerSourceTask"
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(named("apply"))
            .and(takesArguments(1))
            .and(takesArgument(0, named("org.apache.kafka.connect.connector.ConnectRecord"))),
        ConnectSourceRecordInstrumentation.class.getName() + "$TransformAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("apply"))
            .and(takesArguments(2))
            .and(takesArgument(1, named("org.apache.kafka.connect.connector.ConnectRecord"))),
        ConnectSourceRecordInstrumentation.class.getName() + "$ContextTransformAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("convertTransformedRecord"))
            .and(returns(named("org.apache.kafka.clients.producer.ProducerRecord"))),
        ConnectSourceRecordInstrumentation.class.getName() + "$ConvertAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("recordActiveTopic"))
            .and(takesArguments(1))
            .and(takesArgument(0, named("java.lang.String"))),
        ConnectSourceRecordInstrumentation.class.getName() + "$ActiveTopicAdvice");
  }

  public static class TransformAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(0) Object record) {
      DebeziumSourceCheckpoint.beforeTransform(record);
    }
  }

  public static class ContextTransformAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(@Advice.Argument(1) Object record) {
      DebeziumSourceCheckpoint.beforeTransform(record);
    }
  }

  public static class ConvertAdvice {
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Return ProducerRecord<?, ?> producerRecord) {
      DebeziumSourceCheckpoint.afterConvert(producerRecord);
    }
  }

  public static class ActiveTopicAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter() {
      return rootContext().attach();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Enter ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }
  }
}
