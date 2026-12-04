package datadog.trace.instrumentation.aws.v1.lambda;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.aws.v1.lambda.LambdaHandlerDecorator.INVOCATION_SPAN_NAME;
import static net.bytebuddy.asm.Advice.Enter;
import static net.bytebuddy.asm.Advice.OnMethodEnter;
import static net.bytebuddy.asm.Advice.OnMethodExit;
import static net.bytebuddy.asm.Advice.Origin;
import static net.bytebuddy.asm.Advice.This;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.google.auto.service.AutoService;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.ResourceNamePriorities;
import datadog.trace.config.inversion.ConfigHelper;
import java.io.InputStream;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public class LambdaHandlerInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  // these must remain as String literals so they can be easily be shared (copied) with the nested
  // advice classes
  private static final String HANDLER_ENV_NAME = "_HANDLER";

  public LambdaHandlerInstrumentation() {
    super("aws-lambda");
  }

  @Override
  public String hierarchyMarkerType() {
    return "com.amazonaws.services.lambda.runtime.RequestStreamHandler";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(
        named(hierarchyMarkerType())
            .or(named("com.amazonaws.services.lambda.runtime.RequestHandler")));
  }

  @Override
  protected boolean defaultEnabled() {
    return ConfigHelper.env(HANDLER_ENV_NAME) != null;
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // lambda under the hood converts all handlers to streaming handlers via
    // lambdainternal.EventHandlerLoader$PojoHandlerAsStreamHandler.handleRequest
    // full spec here : https://docs.aws.amazon.com/lambda/latest/dg/java-handler.html
    transformer.applyAdvice(
        isMethod()
            .and(named("handleRequest"))
            .and(takesArguments(3))
            // arg0 must be exactly InputStream so the advice can write it back.
            .and(takesArgument(0, InputStream.class))
            .and(takesArgument(2, named("com.amazonaws.services.lambda.runtime.Context"))),
        getClass().getName() + "$ExtensionCommunicationAdvice");
  }

  public static class ExtensionCommunicationAdvice {
    @OnMethodEnter(suppress = Throwable.class)
    static ContextScope enter(
        @This final Object that,
        @Advice.Argument(value = 0, readOnly = false) InputStream in,
        @Advice.Argument(1) final Object out,
        @Advice.Argument(2) final Context awsContext,
        @Origin("#m") final String methodName,
        @Advice.Local("nativeInvocation") AgentTracer.LambdaInvocation nativeInvocation) {

      if (CallDepthThreadLocalMap.incrementCallDepth(RequestHandler.class) > 0) {
        return null;
      }
      if (AgentTracer.get().isNativeLambdaTracingEnabled()) {
        try {
          nativeInvocation =
              AgentTracer.get()
                  .startLambdaInvocation(
                      in,
                      awsContext.getAwsRequestId(),
                      awsContext.getFunctionName(),
                      awsContext.getFunctionVersion(),
                      awsContext.getInvokedFunctionArn());
          if (nativeInvocation != null) {
            // Extract invocation/AppSec context before removing the injected carrier.
            if (Config.get().isLambdaStripInjectedContextEnabled()) {
              InputStream stripped = StripInjectedContext.replaceInputStream(in);
              if (stripped != null) {
                in = stripped;
              }
            }
            return nativeInvocation.activate();
          }
        } catch (Throwable failure) {
          try {
            if (nativeInvocation != null) {
              try {
                nativeInvocation.onExit(null, null);
              } finally {
                nativeInvocation.finish();
              }
            }
          } finally {
            CallDepthThreadLocalMap.reset(RequestHandler.class);
          }
        }
        CallDepthThreadLocalMap.reset(RequestHandler.class);
        return null;
      }
      String lambdaRequestId = awsContext.getAwsRequestId();
      AgentSpanContext lambdaContext = AgentTracer.get().notifyLambdaStart(in, lambdaRequestId);
      // Skip the strip pass entirely (extra read/parse/re-serialize) unless explicitly enabled.
      if (Config.get().isLambdaStripInjectedContextEnabled()) {
        InputStream stripped = StripInjectedContext.replaceInputStream(in);
        if (stripped != null) {
          in = stripped;
        }
      }

      final AgentSpan span;
      if (null == lambdaContext) {
        span = startSpan("java-aws-sdk", INVOCATION_SPAN_NAME);
      } else {
        span = startSpan("java-aws-sdk", INVOCATION_SPAN_NAME, lambdaContext);
      }
      span.setSpanType(InternalSpanTypes.SERVERLESS);
      span.setTag("request_id", lambdaRequestId);

      final ContextScope scope = activateSpan(span);
      return scope;
    }

    @OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    static void exit(
        @Origin String method,
        @Enter final ContextScope scope,
        @Advice.Argument(1) final Object result,
        @Advice.Argument(2) final Context awsContext,
        @Advice.Thrown final Throwable throwable,
        @Advice.Local("nativeInvocation") final AgentTracer.LambdaInvocation nativeInvocation) {

      if (scope == null) {
        return;
      }

      CallDepthThreadLocalMap.reset(RequestHandler.class);

      if (nativeInvocation != null) {
        try {
          nativeInvocation.onExit(result, throwable);
        } finally {
          try {
            scope.close();
          } finally {
            nativeInvocation.finish();
          }
        }
        return;
      }

      final AgentSpan span = spanFromScope(scope);
      try {
        if (throwable != null) {
          span.addThrowable(throwable);
        }

        AgentTracer.get().notifyAppSecEnd(span, throwable == null ? result : null);
      } finally {
        // Force the resource name back to the literal placeholder marker right
        // before finish so that the Datadog Lambda Extension's filter
        // (filter_span_from_lambda_library_or_runtime in
        // bottlecap/src/traces/trace_processor.rs, which compares
        // span.resource == "dd-tracer-serverless-span") drops the placeholder.
        // Other instrumentation (HTTP/JAX-RS) may have overwritten it with the
        // route ("POST /") during the invocation, in which case the extension
        // would fail to dedup, leading to the placeholder leaking to the backend
        // with parent_id=0 and detaching the inferred apigateway root from the
        // rest of the trace.
        // Use TAG_INTERCEPTOR priority because DDSpanContext.setResourceName
        // ignores writes whose priority is below the current resource priority,
        // and the HTTP/JAX-RS instrumentation will already have written
        // HTTP_FRAMEWORK_ROUTE (3) by this point.
        span.setResourceName(INVOCATION_SPAN_NAME, ResourceNamePriorities.TAG_INTERCEPTOR);
        scope.close();
        span.finish();
        AgentTracer.get()
            .notifyExtensionEnd(span, result, null != throwable, awsContext.getAwsRequestId());
      }
    }
  }
}
