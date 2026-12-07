package datadog.trace.api.datastreams;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;

/**
 * A Data Streams service name override carried in the {@link Context}. The executor instrumentation
 * propagates the context with each task, so work a Kafka Connect task submits to a pool reports
 * under that task's connector, whichever pool thread runs it.
 */
public final class DataStreamsServiceName {
  private static final ContextKey<String> KEY = ContextKey.named("dsm-service-name");

  // Set once a name is attached, so applications that never attach one skip the context lookup
  private static volatile boolean attached;

  private DataStreamsServiceName() {}

  /** Attaches the current context with this service name. Close the scope to restore it. */
  public static ContextScope attach(String serviceName) {
    if (!attached) {
      attached = true;
    }
    return Context.current().with(KEY, serviceName).attach();
  }

  /** The service name carried by the current context, or null. */
  public static String current() {
    return attached ? Context.current().get(KEY) : null;
  }
}
