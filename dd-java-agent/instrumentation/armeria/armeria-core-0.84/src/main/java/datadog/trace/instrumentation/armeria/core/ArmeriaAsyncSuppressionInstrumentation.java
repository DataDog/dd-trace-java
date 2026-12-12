package datadog.trace.instrumentation.armeria.core;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class ArmeriaAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForKnownTypes {

  private static final String HTTP_CLIENT_FACTORY = "com.linecorp.armeria.client.HttpClientFactory";
  private static final String HTTP_CHANNEL_POOL = "com.linecorp.armeria.client.HttpChannelPool";

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {HTTP_CLIENT_FACTORY, HTTP_CHANNEL_POOL};
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    // Armeria runs its own codec/pipeline, so the active request span captured during connection
    // pool creation and channel connect will have no consumers.
    return named("pool")
        .and(isDeclaredBy(named(HTTP_CLIENT_FACTORY)))
        .or(named("connect").and(isDeclaredBy(named(HTTP_CHANNEL_POOL))));
  }
}
