package datadog.trace.instrumentation.vertx_4_0.server;

import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activateSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.decorator.http.HttpResourceDecorator.HTTP_RESOURCE_DECORATOR;
import static datadog.trace.instrumentation.vertx_4_0.server.VertxDecorator.DECORATE;
import static datadog.trace.instrumentation.vertx_4_0.server.VertxDecorator.INSTRUMENTATION_NAME;

import datadog.appsec.api.blocking.BlockingException;
import datadog.context.ContextScope;
import datadog.trace.api.appsec.route.NormalizedRouteHelper;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.instrumentation.vertx_web.VertxNormalizedRoute;
import io.vertx.core.Handler;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.impl.RouteImpl;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RouteHandlerWrapper implements Handler<RoutingContext> {
  private static final Logger log = LoggerFactory.getLogger(RouteHandlerWrapper.class);

  static final String PARENT_SPAN_CONTEXT_KEY = AgentSpan.class.getName() + ".parent";
  static final String HANDLER_SPAN_CONTEXT_KEY = AgentSpan.class.getName() + ".handler";
  static final String ROUTE_CONTEXT_KEY = "dd." + Tags.HTTP_ROUTE;

  private final Handler<RoutingContext> actual;
  private final boolean spanStarter;

  /** Declared path of each route. */
  private final ContextStore<Route, String> declaredPaths;

  public RouteHandlerWrapper(
      final Handler<RoutingContext> handler, final ContextStore<Route, String> declaredPaths) {
    actual = handler;
    this.declaredPaths = declaredPaths;
    // When mounting a sub router, the handler is a method reference to the routers handleContext
    // method this skips that. This prevents routers from creating a span during handling. In the
    // event a route is not found, without this code, a span would be created for the router when
    // it shouldn't
    spanStarter = !handler.getClass().getName().startsWith(RouteImpl.class.getName());
  }

  @Override
  public void handle(final RoutingContext routingContext) {
    final AtomicReference<AgentSpan> spanReference = routingContext.get(HANDLER_SPAN_CONTEXT_KEY);
    AgentSpan span = spanReference == null ? null : spanReference.get();
    if (spanStarter) {
      if (span == null) {
        AgentSpan parentSpan = activeSpan();
        routingContext.put(PARENT_SPAN_CONTEXT_KEY, parentSpan);

        span = startSpan("vertx", INSTRUMENTATION_NAME);
        routingContext.put(HANDLER_SPAN_CONTEXT_KEY, new AtomicReference<>(span));

        routingContext.response().endHandler(new EndHandlerWrapper(routingContext));
        // Fallback finish path: HttpServerResponse.endHandler is silently skipped
        // by Vert.x's Http1xServerResponse.end() when the underlying connection
        // has already closed (Http1xServerResponse#end gates `endHandler.handle()`
        // behind `!closed`). This happens in synthetic transports such as
        // quarkus-amazon-lambda-rest's virtual Netty channel, where writes and
        // close are synchronous in-memory, leaving the route-handler span unfinished
        // and orphaning all jakarta-rs.request / aws.http child spans in the trace.
        // RoutingContext#addEndHandler fires on routing-context completion regardless
        // of underlying connection state and on both success and failure.
        routingContext.addEndHandler(ar -> finishHandlerSpan(routingContext));
        DECORATE.afterStart(span);
        span.setResourceName(DECORATE.className(actual.getClass()));
      }
      setRoute(routingContext);
    }

    try (final ContextScope scope = span != null ? activateSpan(span) : null) {
      try {
        actual.handle(routingContext);
      } catch (final Throwable t) {
        DECORATE.onError(span, t);
        if (t instanceof BlockingException) {
          // AppSec uses BlockingException as control flow after committing a blocking response
          // from advice such as WafPublishingBodyHandler and RoutingContextJsonAdvice. Finish
          // immediately because that abort path may bypass Vert.x response/routing end callbacks.
          finishHandlerSpan(routingContext);
        }
        throw t;
      }
    }
  }

  /** Atomically claim the span so concurrent completion hooks finish it once. */
  static void finishHandlerSpan(final RoutingContext routingContext) {
    final AtomicReference<AgentSpan> spanReference = routingContext.get(HANDLER_SPAN_CONTEXT_KEY);
    final AgentSpan span = spanReference == null ? null : spanReference.getAndSet(null);
    if (span == null) {
      return;
    }
    DECORATE.onResponse(span, routingContext.response());
    span.finish();
  }

  private void setRoute(RoutingContext routingContext) {
    final AgentSpan parentSpan = routingContext.get(PARENT_SPAN_CONTEXT_KEY);
    if (parentSpan == null) {
      return;
    }

    final String method = routingContext.request().method().name();
    final String mountPoint = routingContext.mountPoint();

    String path = routingContext.currentRoute().getPath();
    if (path == null) {
      // getName returns the name of the route, if not path or the pattern or null
      path = routingContext.currentRoute().getName();
    }

    if (mountPoint != null && path != null) {
      final String noBackslashhMountPoint =
          mountPoint.endsWith("/")
              ? mountPoint.substring(0, mountPoint.lastIndexOf("/"))
              : mountPoint;
      path = noBackslashhMountPoint + path;
    }
    if (method != null && path != null && shouldUpdateRoute(routingContext, parentSpan, path)) {
      routingContext.put(ROUTE_CONTEXT_KEY, path);
      HTTP_RESOURCE_DECORATOR.withRoute(parentSpan, method, path, true);
      if (NormalizedRouteHelper.isEnabled()) {
        tagNormalizedRoute(routingContext, parentSpan);
      }
    }
  }

  private void tagNormalizedRoute(final RoutingContext routingContext, final AgentSpan span) {
    try {
      final String declared = declaredPaths.get(routingContext.currentRoute());
      final String mountPoint = routingContext.mountPoint();
      VertxNormalizedRoute.tag(
          span,
          declared,
          VertxNormalizedRoute.vertx4Grammar(),
          mountPoint,
          routingContext.normalizedPath(),
          VertxNormalizedRoute.usesPathParams(mountPoint) ? routingContext.pathParams() : null);
    } catch (Throwable t) {
      log.debug("Failed to collect the Vert.x normalized route", t);
    }
  }

  static boolean shouldUpdateRoute(
      final RoutingContext routingContext, final AgentSpan span, final String path) {
    if (span == null) {
      return false;
    }
    final String currentRoute = routingContext.get(ROUTE_CONTEXT_KEY);
    if (currentRoute != null && currentRoute.equals(path)) {
      return false;
    }
    // do not override route with a "/" if it's already set (it's probably more meaningful)
    return !path.equals("/") || span.getTag(Tags.HTTP_ROUTE) == null;
  }
}
