package datadog.trace.instrumentation.httpclient;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.extendsClass;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.async.AsyncPropagationSuppressingInstrumentation;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public final class HttpClientAsyncSuppressionInstrumentation
    extends AsyncPropagationSuppressingInstrumentation
    implements Instrumenter.CanShortcutTypeMatching {

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {"jdk.internal.net.http.HttpClientImpl"};
  }

  @Override
  public boolean onlyMatchKnownTypes() {
    return false;
  }

  @Override
  public String hierarchyMarkerType() {
    return null;
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return extendsClass(named("java.net.http.HttpClient"));
  }

  @Override
  protected ElementMatcher<? super MethodDescription> suppressedMethods() {
    return named("sendAsync").and(isDeclaredBy(hierarchyMatcher()));
  }
}
