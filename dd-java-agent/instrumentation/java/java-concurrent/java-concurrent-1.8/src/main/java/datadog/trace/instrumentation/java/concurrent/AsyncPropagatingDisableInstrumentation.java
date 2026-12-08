package datadog.trace.instrumentation.java.concurrent;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.instrumentation.java.concurrent.ConcurrentInstrumentationNames.EXECUTOR_INSTRUMENTATION_NAME;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.SuppressAsyncPropagationAdvice;

/**
 * Sometimes classes do lazy initialization for scheduling of tasks. If this is done during a trace
 * it can cause the trace to never be reported. Add matchers below to disable context capture during
 * this period.
 */
@AutoService(InstrumenterModule.class)
public final class AsyncPropagatingDisableInstrumentation extends InstrumenterModule.ContextTracking
    implements Instrumenter.ForKnownTypes, Instrumenter.HasMethodAdvice {

  public AsyncPropagatingDisableInstrumentation() {
    super(EXECUTOR_INSTRUMENTATION_NAME);
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "java.util.concurrent.ScheduledThreadPoolExecutor",
      "org.jvnet.hk2.internal.ServiceLocatorImpl",
      "net.sf.ehcache.store.disk.DiskStorageFactory",
      "org.apache.activemq.broker.TransactionBroker",
      "com.linecorp.armeria.client.HttpClientFactory",
      "com.linecorp.armeria.client.HttpChannelPool"
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    String advice = SuppressAsyncPropagationAdvice.class.getName();
    transformer.applyAdvice(
        namedOneOf("scheduleAtFixedRate", "scheduleWithFixedDelay")
            .and(isDeclaredBy(named("java.util.concurrent.ScheduledThreadPoolExecutor"))),
        advice);
    transformer.applyAdvice(
        namedOneOf("getInjecteeDescriptor", "getService")
            .and(isDeclaredBy(named("org.jvnet.hk2.internal.ServiceLocatorImpl"))),
        advice);
    transformer.applyAdvice(
        named("schedule").and(isDeclaredBy(named("net.sf.ehcache.store.disk.DiskStorageFactory"))),
        advice);
    transformer.applyAdvice(
        named("beginTransaction")
            .and(isDeclaredBy(named("org.apache.activemq.broker.TransactionBroker"))),
        advice);
    // armeria runs its own codec/pipeline, so the active request span captured during connection
    // pool creation and channel connect will have no consumers.
    transformer.applyAdvice(
        named("pool").and(isDeclaredBy(named("com.linecorp.armeria.client.HttpClientFactory"))),
        advice);
    transformer.applyAdvice(
        named("connect").and(isDeclaredBy(named("com.linecorp.armeria.client.HttpChannelPool"))),
        advice);
  }
}
