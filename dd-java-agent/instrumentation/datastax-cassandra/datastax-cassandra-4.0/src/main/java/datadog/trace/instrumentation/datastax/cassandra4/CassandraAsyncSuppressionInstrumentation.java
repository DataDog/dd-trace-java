package datadog.trace.instrumentation.datastax.cassandra4;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class CassandraAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForKnownTypes {

  private static final String FLUSHER =
      "com.datastax.oss.driver.internal.core.channel.DefaultWriteCoalescer$Flusher";
  private static final String SESSION_BUILDER =
      "com.datastax.oss.driver.api.core.session.SessionBuilder";

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {FLUSHER, SESSION_BUILDER};
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    return named("runOnEventLoop")
        .and(isDeclaredBy(named(FLUSHER)))
        .or(named("buildAsync").and(isDeclaredBy(named(SESSION_BUILDER))));
  }
}
