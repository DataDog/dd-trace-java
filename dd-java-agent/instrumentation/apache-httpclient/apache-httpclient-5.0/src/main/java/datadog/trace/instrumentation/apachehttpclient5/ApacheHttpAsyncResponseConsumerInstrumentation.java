package datadog.trace.instrumentation.apachehttpclient5;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.InstrumentationContext;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;

/**
 * Records the response head an async exchange's consumer receives, so the client span reports the
 * server's own answer rather than whatever the consumer makes of it, or whatever a context shared
 * with other requests holds. HttpClient 5 passes every final response to the exchange's consumer
 * through {@code consumeResponse}, before the consumer builds its result.
 */
@AutoService(InstrumenterModule.class)
public class ApacheHttpAsyncResponseConsumerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  public ApacheHttpAsyncResponseConsumerInstrumentation() {
    super(
        "httpasyncclient5", "apache-httpasyncclient5", "httpasyncclient", "apache-httpasyncclient");
  }

  @Override
  public String hierarchyMarkerType() {
    return "org.apache.hc.core5.http.nio.AsyncResponseConsumer";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(hierarchyMarkerType()));
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "org.apache.hc.core5.http.nio.AsyncResponseConsumer",
        // Object, so a retired consumer's marker isn't an application-loader class; see
        // TraceContinuedFutureCallback.REUSED_CONSUMER
        "java.lang.Object");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(named("consumeResponse"))
            .and(takesArguments(4))
            .and(takesArgument(0, named("org.apache.hc.core5.http.HttpResponse"))),
        getClass().getName() + "$ConsumeResponseAdvice");
  }

  public static class ConsumeResponseAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static TraceContinuedFutureCallback<?> onEnter(
        @Advice.This final AsyncResponseConsumer<?> consumer,
        @Advice.Argument(0) final HttpResponse response) {
      return TraceContinuedFutureCallback.beginConsume(
          InstrumentationContext.get(AsyncResponseConsumer.class, Object.class).get(consumer),
          response);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Enter final TraceContinuedFutureCallback<?> callback) {
      if (callback != null) {
        callback.endConsume();
      }
    }
  }
}
