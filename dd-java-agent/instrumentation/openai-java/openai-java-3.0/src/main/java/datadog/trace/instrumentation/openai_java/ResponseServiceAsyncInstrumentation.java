package datadog.trace.instrumentation.openai_java;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.declaresField;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.openai_java.OpenAiDecorator.DECORATE;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import com.openai.core.ClientOptions;
import com.openai.core.http.HttpResponseFor;
import com.openai.core.http.StreamResponse;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseStreamEvent;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class ResponseServiceAsyncInstrumentation
    implements Instrumenter.ForKnownTypes,
        Instrumenter.HasMethodAdvice,
        Instrumenter.WithTypeStructure {
  @Override
  public String[] knownMatchingTypes() {
    return new String[] {
      // openai-java 3.x and 4.x
      "com.openai.services.async.ResponseServiceAsyncImpl$WithRawResponseImpl",
      // openai-java 5.x: the class above only delegates to this class, which the slim
      // openai-java-responses artifact also uses
      "com.openai.services.async.responses.ResponseServiceAsyncImpl$WithRawResponseImpl",
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(named("create"))
            .and(takesArgument(0, named("com.openai.models.responses.ResponseCreateParams")))
            .and(returns(named("java.util.concurrent.CompletableFuture"))),
        getClass().getName() + "$CreateAdvice");

    transformer.applyAdvice(
        isMethod()
            .and(named("createStreaming"))
            .and(takesArgument(0, named("com.openai.models.responses.ResponseCreateParams")))
            .and(returns(named("java.util.concurrent.CompletableFuture"))),
        getClass().getName() + "$CreateStreamingAdvice");
  }

  @Override
  public ElementMatcher<TypeDescription> structureMatcher() {
    // Only the real implementation has createHandler. The 5.x delegating wrapper has only
    // clientOptions and delegate, so this matcher prevents a second, nested span.
    return declaresField(named("clientOptions")).and(declaresField(named("createHandler")));
  }

  public static class CreateAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.Argument(0) final ResponseCreateParams params,
        @Advice.FieldValue("clientOptions") ClientOptions clientOptions) {
      AgentSpan span = DECORATE.startSpan(clientOptions);
      ResponseDecorator.DECORATE.withResponseCreateParams(span, params);
      return activateSpan(span);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter final ContextScope scope,
        @Advice.Return(readOnly = false) CompletableFuture<HttpResponseFor<Response>> future,
        @Advice.Thrown final Throwable err) {
      AgentSpan span = spanFromScope(scope);
      if (err != null || future == null) {
        DECORATE.finishSpan(span, err);
      } else {
        future =
            HttpResponseWrapper.wrapFuture(future, span, ResponseDecorator.DECORATE::withResponse);
      }
      scope.close();
    }
  }

  public static class CreateStreamingAdvice {

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope enter(
        @Advice.Argument(0) final ResponseCreateParams params,
        @Advice.FieldValue("clientOptions") ClientOptions clientOptions) {
      AgentSpan span = DECORATE.startSpan(clientOptions);
      ResponseDecorator.DECORATE.withResponseCreateParams(span, params);
      return activateSpan(span);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void exit(
        @Advice.Enter final ContextScope scope,
        @Advice.Return(readOnly = false)
            CompletableFuture<HttpResponseFor<StreamResponse<ResponseStreamEvent>>> future,
        @Advice.Thrown final Throwable err) {
      AgentSpan span = spanFromScope(scope);
      if (err != null || future == null) {
        DECORATE.finishSpan(span, err);
      } else {
        future =
            HttpStreamResponseWrapper.wrapFuture(
                future, span, ResponseDecorator.DECORATE::withResponseStreamEvents);
      }
      scope.close();
    }
  }
}
