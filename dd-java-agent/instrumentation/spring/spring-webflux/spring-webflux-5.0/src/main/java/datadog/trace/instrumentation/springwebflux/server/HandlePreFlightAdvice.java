package datadog.trace.instrumentation.springwebflux.server;

import net.bytebuddy.asm.Advice;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Sets the route of a CORS preflight. {@code DispatcherHandler.handlePreFlight} only calls {@code
 * HandlerMapping.getHandler}, which records the best-matching pattern, so the route is read once
 * the returned {@link Mono} completes.
 */
public class HandlePreFlightAdvice {
  @Advice.OnMethodExit(suppress = Throwable.class)
  public static void methodExit(
      @Advice.Argument(0) final ServerWebExchange exchange,
      @Advice.Return(readOnly = false) Mono<Void> mono) {
    if (mono != null) {
      mono = mono.doOnSuccess(new AdviceUtils.PreFlightRouteNamer(exchange));
    }
  }
}
