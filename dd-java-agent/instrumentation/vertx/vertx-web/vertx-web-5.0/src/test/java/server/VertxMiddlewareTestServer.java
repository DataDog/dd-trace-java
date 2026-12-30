package server;

import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

public class VertxMiddlewareTestServer extends VertxTestServer {
  @Override
  protected void customizeBeforeRoutes(Router router) {
    router.route().handler(VertxMiddlewareTestServer::firstHandler);
  }

  private static void firstHandler(final RoutingContext ctx) {
    AgentSpan.current().setTag("before", true);
    ctx.next();
  }
}
