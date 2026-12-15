package datadog.trace.instrumentation.rabbitmq.amqp;

import static datadog.trace.api.config.TracerConfig.TRACE_SPAN_ATTRIBUTE_SCHEMA;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.InstrumentationTags.AMQP_COMMAND;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.CLIENT_DECORATE;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.OPERATION_AMQP_OUTBOUND;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.PRODUCER_DECORATE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.impl.AMQCommand;
import com.rabbitmq.client.impl.AMQImpl;
import datadog.context.ContextScope;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tabletest.junit.TableTest;

abstract class RabbitCommandInstrumentationTest extends AbstractInstrumentationTest {
  @ParameterizedTest
  @ValueSource(strings = {"amqp.command", "custom"})
  void commandRefinesItsResourceName(String operation) {
    AgentSpan span = startSpan("rabbitmq-amqp", operation);
    CLIENT_DECORATE.afterStart(span);
    span.setResourceName("Channel.open");
    try (ContextScope ignored = activateSpan(span)) {
      new AMQCommand(new AMQImpl.Channel.Open(""));
      assertEquals("channel.open", span.getResourceName().toString());
      assertEquals("channel.open", span.getTag(AMQP_COMMAND));
    } finally {
      span.finish();
    }
  }

  @Test
  void publishCommandKeepsItsRoutingResource() {
    AgentSpan span = startSpan("rabbitmq-amqp", OPERATION_AMQP_OUTBOUND);
    PRODUCER_DECORATE.afterStart(span);
    PRODUCER_DECORATE.onPublish(span, "exchange", "route");
    String resource = span.getResourceName().toString();
    try (ContextScope ignored = activateSpan(span)) {
      new AMQCommand(new AMQImpl.Basic.Publish(0, "exchange", "route", false, false));
      assertEquals(resource, span.getResourceName().toString());
      assertEquals("basic.publish", span.getTag(AMQP_COMMAND));
    } finally {
      span.finish();
    }
  }

  @Test
  void commandsPreserveDeliverySpan() throws Exception {
    TracedDelegatingConsumer consumer =
        new TracedDelegatingConsumer(
            "orders",
            new DefaultConsumer(null) {
              @Override
              public void handleDelivery(
                  String consumerTag,
                  Envelope envelope,
                  AMQP.BasicProperties properties,
                  byte[] body) {
                AgentSpan span = activeSpan();
                new AMQCommand(new AMQImpl.Channel.Open(""));
                assertEquals("basic.deliver orders", span.getResourceName().toString());
                assertEquals("basic.deliver", span.getTag(AMQP_COMMAND));

                new AMQCommand(new AMQImpl.Basic.Ack(envelope.getDeliveryTag(), false));
                assertEquals("basic.deliver orders", span.getResourceName().toString());
                assertEquals("basic.deliver", span.getTag(AMQP_COMMAND));
              }
            });
    consumer.handleDelivery("consumer", new Envelope(1L, false, "exchange", "route"), null, null);
  }

  @TableTest({
    "Scenario             | operation    | utf8  | kind   | component     | resource            | command      ",
    "Spring listener      | amqp.consume | false |        | rabbitmq-amqp | amqp.consume orders |              ",
    "UTF8 Spring listener | amqp.consume | true  |        | rabbitmq-amqp | amqp.consume orders |              ",
    "broker delivery      | amqp.deliver | false | broker | rabbitmq-amqp | amqp.deliver orders | basic.deliver",
    "UTF8 broker delivery | amqp.deliver | true  | broker | rabbitmq-amqp | amqp.deliver orders | basic.deliver",
    "unrelated component  | amqp.command | true  | client | other         | other resource      |              ",
    "unset span kind      | amqp.command | true  |        | rabbitmq-amqp | custom resource     |              "
  })
  void channelOpenPreservesOtherSpans(
      String operation,
      boolean utf8,
      String kind,
      String component,
      String resource,
      String command) {
    AgentSpan span = startSpan("test", utf8 ? UTF8BytesString.create(operation) : operation);
    span.setTag(Tags.SPAN_KIND, kind);
    span.setTag(Tags.COMPONENT, UTF8BytesString.create(component));
    span.setResourceName(resource);
    span.setTag(AMQP_COMMAND, command);
    try (ContextScope ignored = activateSpan(span)) {
      new AMQCommand(new AMQImpl.Channel.Open(""));
      assertEquals(resource, span.getResourceName().toString());
      assertEquals(command, span.getTag(AMQP_COMMAND));
    } finally {
      span.finish();
    }
  }
}

@WithConfig(key = TRACE_SPAN_ATTRIBUTE_SCHEMA, value = "v0")
class RabbitCommandInstrumentationForkedTest extends RabbitCommandInstrumentationTest {}

@WithConfig(key = TRACE_SPAN_ATTRIBUTE_SCHEMA, value = "v1")
class RabbitCommandInstrumentationV1ForkedTest extends RabbitCommandInstrumentationTest {}
