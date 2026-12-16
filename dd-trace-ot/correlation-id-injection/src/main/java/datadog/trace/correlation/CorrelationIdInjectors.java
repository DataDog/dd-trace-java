package datadog.trace.correlation;

import datadog.trace.api.internal.InternalTracer;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Helper class to enable correlation identifier injection. */
public final class CorrelationIdInjectors {
  private static final Logger log = LoggerFactory.getLogger(CorrelationIdInjectors.class);

  private CorrelationIdInjectors() {}

  /**
   * Registers each applicable correlation identifier injector once for the global scope manager.
   *
   * @param tracer The tracer to register the injectors to.
   */
  public static void register(InternalTracer tracer) {
    for (InjectorType type : InjectorType.values()) {
      type.register(tracer);
    }
  }

  @SuppressForbidden
  private static boolean isClassPresent(String className) {
    try {
      Class.forName(className);
      return true;
    } catch (ClassNotFoundException ignored) {
      return false;
    }
  }

  @SuppressForbidden
  private static void enableInjector(String className, InternalTracer tracer) {
    try {
      Class<?> injectorClass = Class.forName(className);
      injectorClass.getConstructor(InternalTracer.class).newInstance(tracer);
    } catch (ReflectiveOperationException e) {
      log.warn("Failed to enable injector {}.", className, e);
    }
  }

  private enum InjectorType {
    LOG4J("org.apache.log4j.MDC", "datadog.trace.correlation.Log4jCorrelationIdInjector"),
    LOG4J2(
        "org.apache.logging.log4j.ThreadContext",
        "datadog.trace.correlation.Log4j2CorrelationIdInjector"),
    SLF4J_AND_LOGBACK("org.slf4j.MDC", "datadog.trace.correlation.Slf4jCorrelationIdInjector");

    private final String mdcClassName;
    private final String injectorClassName;
    // Guarded by InjectorType.class.
    private boolean registered;

    InjectorType(String mdcClassName, String injectorClassName) {
      this.mdcClassName = mdcClassName;
      this.injectorClassName = injectorClassName;
    }

    void register(InternalTracer tracer) {
      // MDC initialization may call back into tracing; do it outside the registration lock.
      if (!isClassPresent(this.mdcClassName)) {
        return;
      }
      synchronized (InjectorType.class) {
        if (!registered) {
          registered = true;
          try {
            enableInjector(this.injectorClassName, tracer);
          } catch (Throwable failure) {
            registered = false;
            throw failure;
          }
        }
      }
    }
  }
}
