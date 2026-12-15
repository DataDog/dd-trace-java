package datadog.trace.instrumentation.kafka_connect;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.datastreams.DataStreamsServiceName;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.instrumentation.kafka_common.ConnectInternalTopics;
import net.bytebuddy.asm.Advice;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.connect.util.ConnectorTaskId;

/**
 * Reports a Connect task's Data Streams checkpoints under its connector's name, for the whole of
 * {@code WorkerTask.run()}, which covers the task's {@code start()} and any pause. The name is set
 * twice:
 *
 * <ul>
 *   <li>in the context, with Data Streams on, which the executor instrumentation carries with each
 *       task the thread submits, so pool threads run that work under the connector;
 *   <li>on the thread, which threads the task creates inherit, such as a sink's commit coordinator.
 * </ul>
 */
@AutoService(InstrumenterModule.class)
public final class ConnectWorkerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public ConnectWorkerInstrumentation() {
    super("kafka", "kafka-connect");
  }

  @Override
  public String instrumentedType() {
    return "org.apache.kafka.connect.runtime.WorkerTask";
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {"datadog.trace.instrumentation.kafka_common.ConnectInternalTopics"};
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod().and(named("run")).and(takesNoArguments()),
        ConnectWorkerInstrumentation.class.getName() + "$RunAdvice");
  }

  public static class RunAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(@Advice.FieldValue("id") ConnectorTaskId id) {
      ConnectInternalTopics.markConnectWorker();
      String connector = id.connector();
      AgentTracer.get().getDataStreamsMonitoring().setThreadServiceName(connector);
      // Only DSM reads the context's name, and an attached context makes every span activation
      // and pool submission on this thread carry it
      return traceConfig().isDataStreamsEnabled() ? DataStreamsServiceName.attach(connector) : null;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Enter ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
      AgentTracer.get().getDataStreamsMonitoring().clearThreadServiceName();
    }

    public static void muzzleCheck(ConsumerRecord record) {
      // KafkaConsumerInstrumentation only applies for kafka versions with headers
      // Make an explicit call so ConsumerCoordinatorInstrumentation does the same
      record.headers();
    }
  }
}
