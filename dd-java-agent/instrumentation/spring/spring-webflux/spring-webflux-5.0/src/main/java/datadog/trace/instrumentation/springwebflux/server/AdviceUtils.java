package datadog.trace.instrumentation.springwebflux.server;

import static datadog.trace.bootstrap.instrumentation.decorator.http.HttpResourceDecorator.HTTP_RESOURCE_DECORATOR;
import static datadog.trace.instrumentation.springwebflux.server.SpringWebfluxHttpServerDecorator.DECORATE;

import datadog.trace.api.GenericClassValue;
import datadog.trace.api.appsec.route.NormalizedRouteHelper;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import java.util.function.Consumer;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import reactor.core.publisher.SignalType;

public final class AdviceUtils {

  public static final String SPAN_ATTRIBUTE = "datadog.trace.instrumentation.springwebflux.Span";
  public static final String PARENT_SPAN_ATTRIBUTE =
      "datadog.trace.instrumentation.springwebflux.ParentSpan";

  private static final ClassValue<CharSequence> NAMES =
      GenericClassValue.of(type -> {
        String name = type.getName();
        int lambdaIdx = name.lastIndexOf("$$Lambda");
        if (lambdaIdx > -1) {
          return UTF8BytesString.create(
              name.substring(name.lastIndexOf('.') + 1, lambdaIdx) + ".lambda");
        } else {
          return DECORATE.spanNameForMethod(type, "handle");
        }
      });

  public static CharSequence constructOperationName(Object handler) {
    return NAMES.get(handler.getClass());
  }

  /**
   * Sets the route on the server span from the pattern the handler mapping recorded on the
   * exchange.
   *
   * @param handler the resolved handler, or null when it is not known (CORS preflight)
   */
  public static void applyBestMatchingRoute(
      final ServerWebExchange exchange, final Object handler) {
    final AgentSpan parentSpan = exchange.getAttribute(PARENT_SPAN_ATTRIBUTE);
    final PathPattern bestPattern =
        exchange.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    if (parentSpan != null
        && bestPattern != null
        && !bestPattern.getPatternString().equals("/**")) {
      final HttpMethod method = exchange.getRequest().getMethod();
      HTTP_RESOURCE_DECORATOR.withRoute(
          parentSpan, method != null ? method.name() : null, bestPattern.getPatternString());
      if (NormalizedRouteHelper.isEnabled()) {
        WebfluxNormalizedRoute.tagAnnotated(parentSpan, exchange, bestPattern, handler);
      }
    }
  }

  /**
   * Names the route of a CORS preflight once {@code DispatcherHandler.handlePreFlight} has resolved
   * the handler. Preflights never reach a {@code HandlerAdapter}, where the route is set otherwise.
   */
  public static class PreFlightRouteNamer implements Consumer<Object> {
    private final ServerWebExchange exchange;

    public PreFlightRouteNamer(ServerWebExchange exchange) {
      this.exchange = exchange;
    }

    @Override
    public void accept(Object ignored) {
      applyBestMatchingRoute(exchange, null);
    }
  }

  public static class MonoSpanFinisher implements Consumer<Object> {
    private final AgentSpan span;

    public MonoSpanFinisher(AgentSpan span) {
      this.span = span;
    }

    @Override
    public void accept(Object o) {
      if (o instanceof Throwable) {
        span.addThrowable((Throwable) o);
      } else if (o instanceof SignalType && span.phasedFinish()) {
        span.publish();
      }
    }
  }
}
