package datadog.trace.instrumentation.rabbitmq.amqp;

import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.agent.tooling.InstrumenterModule.TargetSystem.CONTEXT_TRACKING;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.extendsClass;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.implementsInterface;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.nameStartsWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static datadog.trace.api.KnownTags.AMQP_DELIVERY_MODE;
import static datadog.trace.api.KnownTags.MESSAGE_SIZE;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.create;
import static datadog.trace.api.datastreams.DataStreamsTags.createWithExchange;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.currentContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.rootContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromContext;
import static datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge.spanFromScope;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.CLIENT_DECORATE;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.CONSUMER_DECORATE;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.OPERATION_AMQP_COMMAND;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.OPERATION_AMQP_OUTBOUND;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.PRODUCER_DECORATE;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.RABBITMQ_AMQP;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.TIME_IN_QUEUE_ENABLED;
import static datadog.trace.instrumentation.rabbitmq.amqp.TextMapInjectAdapter.SETTER;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isVirtual;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Consumer;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.MessageProperties;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.agent.tooling.annotation.AppliesOn;
import datadog.trace.api.Config;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.bootstrap.CallDepthThreadLocalMap;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

@AutoService(InstrumenterModule.class)
public class RabbitChannelInstrumentation extends InstrumenterModule.Tracing
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  public RabbitChannelInstrumentation() {
    super("amqp", "rabbitmq");
  }

  @Override
  public String hierarchyMarkerType() {
    return "com.rabbitmq.client.Channel";
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return implementsInterface(named(hierarchyMarkerType()))
        // Class is added to ignores trie, but it's not final so just being safe
        .and(not(extendsClass(named("reactor.rabbitmq.ChannelProxy"))));
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    // We want the advice applied in a specific order.
    transformer.applyAdvice(
        isPublic()
            .and(isVirtual())
            .and(not(namedOneOf("basicGet", "basicPublish")))
            .and(
                nameStartsWith("basic")
                    .or(nameStartsWith("exchange"))
                    .or(nameStartsWith("queue"))
                    .or(
                        namedOneOf(
                            "asyncCompletableRpc",
                            "asyncRpc",
                            "automaticallyRecover",
                            "confirmSelect",
                            "consumerCount",
                            "flow",
                            "messageCount",
                            "rpc",
                            "txCommit",
                            "txRollback",
                            "txSelect",
                            "waitForConfirms",
                            "waitForConfirmsOrDie"))),
        RabbitChannelInstrumentation.class.getName() + "$ChannelMethodAdvice");
    transformer.applyAdvices(
        isMethod().and(named("basicPublish")).and(takesArguments(6)),
        RabbitChannelInstrumentation.class.getName() + "$ChannelPublishAdvice",
        RabbitChannelInstrumentation.class.getName() + "$ChannelPublishContextPropagationAdvice");
    transformer.applyAdvice(
        isMethod().and(named("basicGet")).and(takesArgument(0, String.class)),
        RabbitChannelInstrumentation.class.getName() + "$ChannelGetAdvice");
    transformer.applyAdvice(
        isMethod()
            .and(named("basicConsume"))
            .and(takesArgument(0, String.class))
            .and(takesArgument(6, named("com.rabbitmq.client.Consumer"))),
        RabbitChannelInstrumentation.class.getName() + "$ChannelConsumeAdvice");
  }

  public static class ChannelMethodAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope onEnter(
        @Advice.This final Channel channel, @Advice.Origin("Channel.#m") final String method) {
      final int callDepth = CallDepthThreadLocalMap.incrementCallDepth(Channel.class);
      if (callDepth > 0) {
        return null;
      }

      final Connection connection = channel.getConnection();
      final int port = connection.getPort();
      final InetAddress address = connection.getAddress();

      final AgentSpan span = startSpan(RABBITMQ_AMQP.toString(), OPERATION_AMQP_COMMAND);
      span.setResourceName(method);
      CLIENT_DECORATE.setPeerPort(span, port);
      CLIENT_DECORATE.afterStart(span);
      CLIENT_DECORATE.onPeerConnection(span, address);
      return activateSpan(span);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void stopSpan(
        @Advice.Enter final ContextScope scope, @Advice.Thrown final Throwable throwable) {
      CallDepthThreadLocalMap.decrementCallDepth(Channel.class);
      if (scope == null) {
        return;
      }
      CLIENT_DECORATE.onError(scope, throwable);
      CLIENT_DECORATE.beforeFinish(scope);
      scope.close();
      spanFromScope(scope).finish();
    }
  }

  public static class ChannelPublishAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static ContextScope setResourceNameAddHeaders(
        @Advice.This final Channel channel,
        @Advice.Argument(0) final String exchange,
        @Advice.Argument(1) final String routingKey,
        @Advice.Argument(4) final AMQP.BasicProperties props,
        @Advice.Argument(5) final byte[] body) {
      final int callDepth = CallDepthThreadLocalMap.incrementCallDepth(Channel.class);
      if (callDepth > 0) {
        return null;
      }

      final Connection connection = channel.getConnection();
      final int port = connection.getPort();
      final InetAddress address = connection.getAddress();
      final Integer deliveryMode = props != null ? props.getDeliveryMode() : null;

      final AgentSpan span = startSpan(RABBITMQ_AMQP.toString(), OPERATION_AMQP_OUTBOUND);
      PRODUCER_DECORATE.setPeerPort(span, port);
      PRODUCER_DECORATE.afterStart(span);
      PRODUCER_DECORATE.onPeerConnection(span, address);
      PRODUCER_DECORATE.onPublish(span, exchange, routingKey);
      span.setTag(MESSAGE_SIZE, body == null ? 0 : body.length);

      if (deliveryMode != null) {
        span.setTag(AMQP_DELIVERY_MODE, deliveryMode);
      }

      return activateSpan(span);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void stopSpan(
        @Advice.Enter final ContextScope scope, @Advice.Thrown final Throwable throwable) {
      CallDepthThreadLocalMap.decrementCallDepth(Channel.class);
      if (scope == null) {
        return;
      }
      PRODUCER_DECORATE.onError(scope, throwable);
      PRODUCER_DECORATE.beforeFinish(scope);
      scope.close();
      spanFromScope(scope).finish();
    }
  }

  @AppliesOn(CONTEXT_TRACKING)
  public static class ChannelPublishContextPropagationAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
        @Advice.Argument(0) final String exchange,
        @Advice.Argument(1) final String routingKey,
        @Advice.Argument(value = 4, readOnly = false) AMQP.BasicProperties props,
        @Advice.Argument(5) final byte[] body) {
      Context context = currentContext();
      if (context == rootContext()) {
        return;
      }
      AgentSpan span = spanFromContext(context);
      Config config = Config.get();
      final boolean isDefaultExchange = exchange == null || exchange.isEmpty();
      final String destination = isDefaultExchange ? routingKey : exchange;
      if (!config.isRabbitPropagationEnabled()
          || config.isRabbitPropagationDisabledForDestination(destination)) return;
      // This is the internal behavior when props are null.  We're just doing it earlier now.
      if (props == null) {
        props = MessageProperties.MINIMAL_BASIC;
      }
      // We need to copy the BasicProperties and provide a header map we can modify
      Map<String, Object> headers = props.getHeaders();
      headers = (headers == null) ? new HashMap<String, Object>() : new HashMap<>(headers);
      if (span != null) {
        if (TIME_IN_QUEUE_ENABLED) {
          RabbitDecorator.injectTimeInQueueStart(headers);
        }
        // With DSM off the DSM propagator injects nothing, so skip building its tags and context.
        if (traceConfig().isDataStreamsEnabled()) {
          final boolean hasRoutingKey = routingKey != null && !routingKey.isEmpty();
          DataStreamsTags tags;
          if (isDefaultExchange && hasRoutingKey) {
            tags = create("rabbitmq", OUTBOUND, RabbitDsmNames.normalize(routingKey));
          } else {
            tags =
                createWithExchange(
                    "rabbitmq", OUTBOUND, RabbitDsmNames.normalize(exchange), hasRoutingKey);
          }
          context = context.with(DataStreamsContext.fromTags(tags));
        }
      }
      defaultPropagator().inject(context, headers, SETTER);
      props =
          new AMQP.BasicProperties(
              props.getContentType(),
              props.getContentEncoding(),
              headers,
              props.getDeliveryMode(),
              props.getPriority(),
              props.getCorrelationId(),
              props.getReplyTo(),
              props.getExpiration(),
              props.getMessageId(),
              props.getTimestamp(),
              props.getType(),
              props.getUserId(),
              props.getAppId(),
              props.getClusterId());
    }
  }

  public static class ChannelGetAdvice {
    @Advice.OnMethodEnter
    public static long takeTimestamp(
        @Advice.Local("placeholderScope") ContextScope placeholderScope,
        @Advice.Local("callDepth") int callDepth) {

      callDepth = CallDepthThreadLocalMap.incrementCallDepth(Channel.class);
      // Don't want RabbitCommandInstrumentation to mess up our actual parent span.
      placeholderScope = activateSpan(noopSpan());
      return System.currentTimeMillis();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void extractAndStartSpan(
        @Advice.This final Channel channel,
        @Advice.Argument(0) final String queue,
        @Advice.Enter final long spanStartMillis,
        @Advice.Local("placeholderScope") final ContextScope placeholderScope,
        @Advice.Local("callDepth") final int callDepth,
        @Advice.Return final GetResponse response,
        @Advice.Thrown final Throwable throwable) {
      try {
        placeholderScope.close(); // noop span, so no need to finish.
        if (callDepth > 0) {
          return;
        }
        final Connection connection = channel.getConnection();
        final Config config = Config.get();
        final boolean propagate =
            config.isRabbitPropagationEnabled()
                && !config.isRabbitPropagationDisabledForDestination(queue);
        final ContextScope scope =
            RabbitDecorator.startReceivingSpan(
                propagate,
                spanStartMillis,
                null != response ? response.getProps() : null,
                null != response ? response.getBody() : null,
                queue);
        final AgentSpan span = spanFromScope(scope);
        CONSUMER_DECORATE.setPeerPort(span, connection.getPort());
        CONSUMER_DECORATE.onGet(span, queue);
        CONSUMER_DECORATE.onPeerConnection(span, connection.getAddress());
        CONSUMER_DECORATE.onError(span, throwable);
        CONSUMER_DECORATE.beforeFinish(span);
        RabbitDecorator.finishReceivingSpan(scope);
      } finally {
        CallDepthThreadLocalMap.decrementCallDepth(Channel.class);
      }
    }
  }

  public static class ChannelConsumeAdvice {
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void wrapConsumer(
        @Advice.Argument(0) final String queue,
        @Advice.Argument(value = 6, readOnly = false) Consumer consumer) {
      // We have to save off the queue name here because it isn't available to the consumer later.
      if (consumer != null && !(consumer instanceof TracedDelegatingConsumer)) {
        consumer = CLIENT_DECORATE.wrapConsumer(queue, consumer);
      }
    }
  }
}
