package datadog.trace.instrumentation.rabbitmq.amqp;

import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.RABBIT_PROPAGATION_DISABLED_QUEUES;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.api.datastreams.DataStreamsContext.fromTags;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.create;
import static datadog.trace.api.datastreams.PathwayContext.PROPAGATION_KEY_BASE64;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.impl.LongStringHelper;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.context.propagation.Propagators;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.Config;
import datadog.trace.api.DDTraceId;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "tracecontext,baggage")
@WithConfig(key = "rabbitmq.time-in-queue.enabled", value = "true")
abstract class RabbitMQConsumerBaggageTest extends AbstractInstrumentationTest {
  private static final String USER_KEY = "user.id";
  private static final String BAGGAGE_HEADER = "baggage";
  private static final String VALUE = "abc 123,+/%é";
  private static final String HEADER = USER_KEY + "=abc%20123%2C+/%25%C3%A9";
  private static final Envelope ENVELOPE = new Envelope(1L, false, "exchange", "route");
  private static final byte[] BODY = new byte[0];

  @TableTest({
    "Scenario                | withTrace | fail ",
    "baggage only            | false     | false",
    "baggage only failure    | false     | true ",
    "trace and baggage       | true      | false",
    "trace and baggage error | true      | true "
  })
  void deliveryPreservesBaggageAndRestoresCaller(boolean withTrace, boolean fail) throws Exception {
    IOException failure = new IOException("handler failure");
    AgentSpan outer = AgentTracer.startSpan("test", "unrelated");
    Baggage outerBaggage = Baggage.create(singletonMap(USER_KEY, "outer"));
    DefaultConsumer handler =
        new DefaultConsumer(null) {
          @Override
          public void handleDelivery(
              String tag, Envelope envelope, AMQP.BasicProperties props, byte[] body)
              throws IOException {
            assertEquals(VALUE, currentUser());
            AgentSpan span = AgentSpan.current();
            assertNotNull(span);
            if (Config.get().isDataStreamsEnabled()) {
              assertTrue(span.spanContext().getPathwayContext().isStarted());
            }
            if (withTrace) {
              assertEquals(
                  DDTraceId.fromHex("00000000000000000000000000000001"), span.getTraceId());
            }
            Map<String, Object> downstream = new HashMap<>();
            Propagators.defaultPropagator()
                .inject(Context.current(), downstream, TextMapInjectAdapter.SETTER);
            assertEquals(HEADER, downstream.get(BAGGAGE_HEADER));
            if (fail) {
              throw failure;
            }
          }
        };
    try (ContextScope ignored = outer.with(outerBaggage).attach()) {
      TracedDelegatingConsumer consumer = new TracedDelegatingConsumer("queue", handler);
      AMQP.BasicProperties props = properties(withTrace);
      if (fail) {
        assertSame(
            failure,
            assertThrows(
                IOException.class, () -> consumer.handleDelivery("tag", ENVELOPE, props, BODY)));
      } else {
        consumer.handleDelivery("tag", ENVELOPE, props, BODY);
      }
      assertSame(outer, AgentSpan.current());
      assertSame(outerBaggage, Baggage.fromContext(Context.current()));
    } finally {
      outer.finish();
    }
    assertNull(Baggage.fromContext(Context.current()));
    if (withTrace) {
      writer.waitForTraces(2);
      long consumerCount =
          writer.stream()
              .flatMap(Collection::stream)
              .filter(span -> span.getResourceName().toString().startsWith("basic.deliver"))
              .filter(span -> span.isError() == fail)
              .count();
      assertEquals(1, consumerCount);
    }
  }

  @Test
  void rootContextSkipsPublishHeaderProcessing() {
    AMQP.BasicProperties properties =
        new AMQP.BasicProperties() {
          @Override
          public Map<String, Object> getHeaders() {
            throw new AssertionError("Root context must not access publish headers");
          }
        };
    assertSame(Context.root(), Context.current());
    RabbitChannelInstrumentation.ChannelPublishContextPropagationAdvice.onEnter(
        "", "queue", properties, BODY);
  }

  @Test
  void messageWithoutHeadersDoesNotInheritUnrelatedBaggage() throws Exception {
    try (ContextScope ignored =
        Context.root().with(Baggage.create(singletonMap(USER_KEY, "outer"))).attach()) {
      TracedDelegatingConsumer consumer =
          new TracedDelegatingConsumer("queue", noBaggageConsumer());
      consumer.handleDelivery("tag", ENVELOPE, null, BODY);
      assertEquals("outer", currentUser());
    }
  }

  @Test
  @WithConfig(key = RABBIT_PROPAGATION_DISABLED_QUEUES, value = "queue")
  void disabledQueueDoesNotExtractBaggage() throws Exception {
    TracedDelegatingConsumer consumer = new TracedDelegatingConsumer("queue", noBaggageConsumer());
    consumer.handleDelivery("tag", ENVELOPE, properties(true), BODY);
    assertNull(currentUser());
  }

  @Test
  void pollingReceiveScopeRestoresItsCaller() throws IOException {
    Baggage outer = Baggage.create(singletonMap(USER_KEY, "outer"));
    try (ContextScope ignored = Context.root().with(outer).attach()) {
      ContextScope receive =
          RabbitDecorator.startReceivingSpan(true, 0, properties(true), BODY, "queue");
      try {
        assertEquals(VALUE, currentUser());
      } finally {
        RabbitDecorator.finishReceivingSpan(receive);
      }
      assertSame(outer, Baggage.fromContext(Context.current()));
    }
  }

  private static DefaultConsumer noBaggageConsumer() {
    return new DefaultConsumer(null) {
      @Override
      public void handleDelivery(
          String tag, Envelope envelope, AMQP.BasicProperties props, byte[] body) {
        assertNull(currentUser());
      }
    };
  }

  private static AMQP.BasicProperties properties(boolean withTrace) throws IOException {
    Map<String, Object> headers = new HashMap<>();
    headers.put(BAGGAGE_HEADER, LongStringHelper.asLongString(HEADER));
    if (withTrace) {
      headers.put("traceparent", "00-00000000000000000000000000000001-0000000000000002-01");
    }
    if (Config.get().isDataStreamsEnabled()) {
      PathwayContext pathway = AgentTracer.get().getDataStreamsMonitoring().newPathwayContext();
      pathway.setCheckpoint(fromTags(create("rabbitmq", OUTBOUND, "queue")), point -> {});
      headers.put(PROPAGATION_KEY_BASE64, pathway.encode());
    }
    headers.put(RabbitDecorator.RABBITMQ_PRODUCED_KEY, System.currentTimeMillis() - 10);
    return new AMQP.BasicProperties.Builder().headers(headers).build();
  }

  private static String currentUser() {
    Baggage baggage = Baggage.fromContext(Context.current());
    return baggage == null ? null : baggage.asMap().get(USER_KEY);
  }
}

class RabbitMQConsumerBaggageForkedTest extends RabbitMQConsumerBaggageTest {}

@WithConfig(key = "rabbitmq.time-in-queue.enabled", value = "false")
class RabbitMQConsumerBaggageWithoutQueueForkedTest extends RabbitMQConsumerBaggageTest {}

@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class RabbitMQConsumerBaggageSwapForkedTest extends RabbitMQConsumerBaggageTest {}

@WithConfig(key = DATA_STREAMS_ENABLED, value = "true")
class RabbitMQConsumerBaggageDataStreamsForkedTest extends RabbitMQConsumerBaggageTest {}
