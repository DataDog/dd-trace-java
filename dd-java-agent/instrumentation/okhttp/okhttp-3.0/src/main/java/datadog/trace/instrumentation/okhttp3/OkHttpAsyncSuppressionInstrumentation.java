package datadog.trace.instrumentation.okhttp3;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class OkHttpAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation implements Instrumenter.ForKnownTypes
{
  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
        "okhttp3.ConnectionPool",
        "okhttp3.internal.connection.RealConnectionPool"
    };
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    return named("put").and(isDeclaredBy(namedOneOf(knownMatchingTypes())));
  }
}
