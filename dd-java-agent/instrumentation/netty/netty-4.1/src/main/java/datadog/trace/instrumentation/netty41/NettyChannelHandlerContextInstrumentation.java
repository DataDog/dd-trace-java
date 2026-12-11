package datadog.trace.instrumentation.netty41;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameStartsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.instrumentation.netty41.AttributeKeys.CONTEXT_ATTRIBUTE_KEY;
import static datadog.trace.instrumentation.netty41.NettyChannelPipelineInstrumentation.ADDITIONAL_INSTRUMENTATION_NAMES;
import static datadog.trace.instrumentation.netty41.NettyChannelPipelineInstrumentation.INSTRUMENTATION_NAME;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import com.google.auto.service.AutoService;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.instrumentation.netty41.client.HttpClientResponseTracingHandler;
import datadog.trace.instrumentation.netty41.client.NettyHttpClientDecorator;
import datadog.trace.instrumentation.netty41.server.NettyHttpServerDecorator;
import io.netty.channel.ChannelHandlerContext;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public class NettyChannelHandlerContextInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy,
    Instrumenter.HasMethodAdvice
{
  public NettyChannelHandlerContextInstrumentation() {
    super(INSTRUMENTATION_NAME, ADDITIONAL_INSTRUMENTATION_NAMES);
  }

  @Override
  public String hierarchyMarkerType() {
    return "io.netty.channel.ChannelHandlerContext";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(hierarchyMarkerType()));
  }

  @Override
  public String[] helperClassNames() {
    return new String[] {
        packageName + ".AttributeKeys",
        packageName + ".ServerRequestContext",
        packageName + ".client.NettyHttpClientDecorator",
        packageName + ".client.HttpClientResponseTracingHandler",
        packageName + ".server.ResponseExtractAdapter",
        packageName + ".server.NettyHttpServerDecorator",
        packageName + ".server.NettyHttpServerDecorator$NettyBlockResponseFunction",
        packageName + ".server.BlockingResponseHandler",
        packageName + ".server.BlockingResponseHandler$IgnoreAllWritesHandler",
        packageName + ".server.BlockingResponseHandler$PendingBlockResponse",
        packageName + ".server.HttpServerRequestTracingHandler",
        packageName + ".server.HttpServerResponseTracingHandler",
        packageName + ".server.HttpServerTracingHandler"
    };
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        // this may be overly aggressive:
        isMethod().and(nameStartsWith("fire")).and(isPublic()),
        NettyChannelHandlerContextInstrumentation.class.getName() + "$FireAdvice"
    );
  }

  public static class FireAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope scopeSpan(@Advice.This final ChannelHandlerContext ctx) {
      final Context channelContext = ctx.channel().attr(CONTEXT_ATTRIBUTE_KEY).get();
      final AgentSpan channelSpan = spanFromContext(channelContext);
      if (channelSpan == null) {
        return null;
      }
      final Context current = currentContext();
      if (channelSpan == spanFromContext(current)
          || HttpClientResponseTracingHandler.isCallbackSpan(channelSpan)) {
        // don't modify the scope
        return null;
      }
      // Restore captured context for empty client callers such as TLS completion callbacks.
      // Otherwise preserve live context, including baggage added by server or forwarding handlers.
      if ((current == rootContext() || current == noopSpan())
          && ServerRequestContext.currentRequest(ctx.channel()) == null) {
        return channelContext.attach();
      }
      return channelSpan.attachWithContext();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void close(@Advice.Enter final ContextScope scope) {
      if (scope != null) {
        scope.close();
      }
    }

    @SuppressWarnings("DataFlowIssue")
    private void muzzleCheck() {
      NettyHttpClientDecorator.DECORATE.afterStart(null);
      NettyHttpServerDecorator.DECORATE.afterStart(null);
    }
  }
}
