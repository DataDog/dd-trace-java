package datadog.trace.instrumentation.rabbitmq.amqp;

import static datadog.trace.api.config.GeneralConfig.DATA_STREAMS_ENABLED;
import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static datadog.trace.api.config.TracerConfig.TRACE_PROPAGATION_STYLE;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.BAGGAGE_CONCERN;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.blackholeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.noopSpan;
import static datadog.trace.instrumentation.rabbitmq.amqp.RabbitDecorator.RABBITMQ_PRODUCED_KEY;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import com.rabbitmq.client.AMQP;
import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.context.propagation.CarrierSetter;
import datadog.context.propagation.CarrierVisitor;
import datadog.context.propagation.Propagator;
import datadog.context.propagation.Propagators;
import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

@WithConfig(key = TRACE_PROPAGATION_STYLE, value = "tracecontext,baggage")
@WithConfig(key = "rabbitmq.time-in-queue.enabled", value = "true")
abstract class RabbitMQPublishBaggageTest extends AbstractInstrumentationTest {
  private static final String USER_KEY = "user.id";
  private static final String BAGGAGE_HEADER = "baggage";
  private static final String VALUE = "alice";

  @Test
  void rootContextSkipsPublishHeaderProcessing() {
    AMQP.BasicProperties properties = new AMQP.BasicProperties() {
      @Override
      public Map<String, Object> getHeaders() {
        throw new AssertionError("Root context must not access publish headers");
      }
    };
    assertSame(Context.root(), Context.current());
    RabbitChannelInstrumentation.ChannelPublishContextPropagationAdvice.onEnter(
        "",
        "queue",
        properties,
        new byte[0]
    );
  }

  @Test
  void baggageOnlyPublishSkipsTimeInQueue() {
    assertNull(assertPublishPreservesBaggage(null).get(RABBITMQ_PRODUCED_KEY));
  }

  @TableTest({
    "scenario        | blackhole",
    "no-op span      | false    ",
    "black-hole span | true     "
  })
  @WithConfig(key = DATA_STREAMS_ENABLED, value = "false")
  void invalidSpanDoesNotSuppressBaggage(boolean blackhole) {
    AgentSpan span = blackhole ? blackholeSpan() : noopSpan();
    assertFalse(span.isValid());
    assertPublishPreservesBaggage(span);
  }

  private static Map<?, ?> assertPublishPreservesBaggage(AgentSpan span) {
    Propagator original = Propagators.forConcern(BAGGAGE_CONCERN);
    RecordingPropagator recording = new RecordingPropagator(original);
    Baggage baggage = Baggage.create(singletonMap(USER_KEY, VALUE));
    try {
      Propagators.register(BAGGAGE_CONCERN, recording);
      try (ContextScope ignored = Context.root().with(baggage).with(span).attach()) {
        assertSame(span, AgentSpan.current());
        // Invoke propagation without the tracing advice, which would create a producer span.
        RabbitChannelInstrumentation.ChannelPublishContextPropagationAdvice.onEnter(
            "",
            "queue",
            new AMQP.BasicProperties(),
            new byte[0]
        );
        assertSame(span, AgentSpan.current());
        assertSame(baggage, Baggage.fromContext(Context.current()));
      }
    } finally {
      Propagators.register(BAGGAGE_CONCERN, original);
    }
    assertNotNull(recording.headers);
    assertEquals(USER_KEY + "=" + VALUE, recording.headers.get(BAGGAGE_HEADER));
    assertNull(recording.headers.get("traceparent"));
    assertNull(Baggage.fromContext(Context.current()));
    return recording.headers;
  }

  private static final class RecordingPropagator implements Propagator {
    private final Propagator delegate;
    private Map<?, ?> headers;

    private RecordingPropagator(Propagator delegate) {
      this.delegate = delegate;
    }

    @Override
    public <C> void inject(Context context, C carrier, CarrierSetter<C> setter) {
      delegate.inject(context, carrier, setter);
      headers = (Map<?, ?>) carrier;
    }

    @Override
    public <C> Context extract(Context context, C carrier, CarrierVisitor<C> visitor) {
      return delegate.extract(context, carrier, visitor);
    }
  }
}

class RabbitMQPublishBaggageForkedTest extends RabbitMQPublishBaggageTest {
}

@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class RabbitMQPublishBaggageSwapForkedTest extends RabbitMQPublishBaggageTest {
}
