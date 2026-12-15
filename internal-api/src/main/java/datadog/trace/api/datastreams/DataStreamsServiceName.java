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

  /** Stands for "no name", which hides the thread's own. Payloads treat an empty name as none. */
  public static final String NO_NAME = "";

  // Set once a name is attached, so applications that never attach one skip the context lookup
  private static volatile boolean attached;

  private DataStreamsServiceName() {}

  /**
   * Attaches the current context with this service name, or with {@link #NO_NAME} when it is null.
   * Close the scope to restore the previous context.
   */
  public static ContextScope attach(String serviceName) {
    return with(Context.current(), serviceName).attach();
  }

  /** The given context with this service name, or with {@link #NO_NAME} when it is null. */
  public static Context with(Context context, String serviceName) {
    if (!attached) {
      attached = true;
    }
    return context.with(KEY, serviceName != null ? serviceName : NO_NAME);
  }

  /**
   * The service name carried by the current context: null when it carries none, {@link #NO_NAME}
   * when it carries "no name".
   */
  public static String current() {
    return attached ? Context.current().get(KEY) : null;
  }
}
