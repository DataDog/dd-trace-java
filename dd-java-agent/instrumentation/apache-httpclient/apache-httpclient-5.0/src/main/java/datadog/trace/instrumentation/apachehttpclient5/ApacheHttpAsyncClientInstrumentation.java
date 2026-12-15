package datadog.trace.instrumentation.apachehttpclient5;

import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.apachehttpclient5.ApacheHttpClientDecorator.APACHE_HTTP_CLIENT;
import static datadog.trace.instrumentation.apachehttpclient5.ApacheHttpClientDecorator.DECORATE;
import static datadog.trace.instrumentation.apachehttpclient5.ApacheHttpClientDecorator.HTTP_REQUEST;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.context.ContextContinuation;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.nio.AsyncRequestProducer;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.protocol.BasicHttpContext;
import org.apache.hc.core5.http.protocol.HttpContext;

@AutoService(InstrumenterModule.class)
public class ApacheHttpAsyncClientInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.CanShortcutTypeMatching, Instrumenter.HasMethodAdvice {

  public ApacheHttpAsyncClientInstrumentation() {
    super(
        "httpasyncclient5", "apache-httpasyncclient5", "httpasyncclient", "apache-httpasyncclient");
  }

  @Override
  public boolean onlyMatchKnownTypes() {
    return isShortcutMatchingEnabled(false);
  }

  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      "org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient",
      "org.apache.hc.client5.http.impl.async.AbstractHttpAsyncClientBase",
      "org.apache.hc.client5.http.impl.async.AbstractMinimalHttpAsyncClientBase",
      "org.apache.hc.client5.http.impl.async.MinimalHttpAsyncClient",
      "org.apache.hc.client5.http.impl.async.MinimalH2AsyncClient",
      "org.apache.hc.client5.http.impl.async.InternalAbstractHttpAsyncClient",
      "org.apache.hc.client5.http.impl.async.InternalHttpAsyncClient",
      "org.apache.hc.client5.http.impl.async.InternalH2AsyncClient"
    };
  }

  @Override
  public String hierarchyMarkerType() {
    return "org.apache.hc.client5.http.async.HttpAsyncClient";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(hierarchyMarkerType()));
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(
        "org.apache.hc.core5.http.nio.AsyncResponseConsumer",
        // a name, not a class literal: loading the helper here would need HttpClient on our
        // classpath
        packageName + ".TraceContinuedFutureCallback");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvices(
        isMethod()
            .and(named("execute"))
            .and(takesArguments(5))
            .and(takesArgument(0, named("org.apache.hc.core5.http.nio.AsyncRequestProducer")))
            .and(takesArgument(1, named("org.apache.hc.core5.http.nio.AsyncResponseConsumer")))
            .and(takesArgument(2, named("org.apache.hc.core5.http.nio.HandlerFactory")))
            .and(takesArgument(3, named("org.apache.hc.core5.http.protocol.HttpContext")))
            .and(takesArgument(4, named("org.apache.hc.core5.concurrent.FutureCallback"))),
        this.getClass().getName() + "$ClientContextPropagationAdvice",
        this.getClass().getName() + "$ClientAdvice");
  }

  @AppliesOn(CONTEXT_TRACKING)
  @SuppressFBWarnings("UC_USELESS_OBJECT")
  public static class ClientContextPropagationAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
        @Advice.Argument(value = 0, readOnly = false) AsyncRequestProducer requestProducer) {
      final DelegatingRequestProducer delegatingRequestProducer =
          new DelegatingRequestProducer(requestProducer);
      delegatingRequestProducer.setInjectContext(true);
      requestProducer = delegatingRequestProducer;
    }
  }

  public static class ClientAdvice {
    @SuppressFBWarnings("UC_USELESS_OBJECT")
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope methodEnter(
        @Advice.Argument(value = 0, readOnly = false) AsyncRequestProducer requestProducer,
        @Advice.Argument(1) final AsyncResponseConsumer<?> responseConsumer,
        @Advice.Argument(value = 3, readOnly = false) HttpContext context,
        @Advice.Argument(value = 4, readOnly = false) FutureCallback<?> futureCallback,
        @Advice.Local("tracingCallback") TraceContinuedFutureCallback<?> localCallback) {

      final ContextContinuation parentContinuation = currentContext().capture();
      final AgentSpan clientSpan = startSpan(APACHE_HTTP_CLIENT.toString(), HTTP_REQUEST);
      final ContextScope clientScope = activateSpan(clientSpan);
      DECORATE.afterStart(clientSpan);

      if (context == null) {
        context = new BasicHttpContext();
      }

      if (!(requestProducer instanceof DelegatingRequestProducer)) {
        requestProducer = new DelegatingRequestProducer(requestProducer);
      }

      ((DelegatingRequestProducer) requestProducer).setSpan(clientSpan);
      final TraceContinuedFutureCallback<?> tracingCallback =
          new TraceContinuedFutureCallback<>(
              parentContinuation, clientSpan, context, futureCallback);
      if (responseConsumer != null) {
        // lets the consumer record the response head it receives for this exchange
        tracingCallback.attachTo(
            InstrumentationContext.get(
                AsyncResponseConsumer.class, TraceContinuedFutureCallback.class),
            responseConsumer);
      }
      localCallback = tracingCallback;
      futureCallback = tracingCallback;

      return clientScope;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void methodExit(
        @Advice.Enter final ContextScope scope,
        @Advice.Return final Object result,
        @Advice.Thrown final Throwable throwable,
        @Advice.Local("tracingCallback") final TraceContinuedFutureCallback<?> localCallback) {
      if (scope == null) {
        return;
      }
      final AgentSpan span = spanFromScope(scope);
      if (throwable != null) {
        if (localCallback != null) {
          localCallback.detachFromConsumer(); // the exchange never started
        }
        DECORATE.onError(span, throwable);
        DECORATE.beforeFinish(span);
        scope.close();
        span.finish();
      } else {
        scope.close();
      }
    }
  }
}
