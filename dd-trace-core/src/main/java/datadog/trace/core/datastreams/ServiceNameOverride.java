package datadog.trace.core.datastreams;

import datadog.trace.api.datastreams.DataStreamsServiceName;

/**
 * The Data Streams service name override of the current thread.
 *
 * <p>A name in the current context ({@link DataStreamsServiceName}) wins. The executor
 * instrumentation carries the context with each task, so a pool thread runs each task under the
 * name of whoever submitted it. Otherwise the thread's own name applies. A thread inherits it from
 * the thread that creates it, except JDK {@code ThreadPoolExecutor} and {@code ForkJoinPool} worker
 * threads, whose tasks bring their own names: a pool created from a named thread would otherwise
 * report every later task under that name.
 *
 * <p>{@link ThreadLocal#get()} creates the thread's map even when no value was set, and every
 * thread copies the inheritable map of the thread that created it. Until some thread sets a name,
 * which only Kafka Connect does, reads don't touch any map.
 */
final class ServiceNameOverride extends InheritableThreadLocal<String> {
  private volatile boolean used;

  @Override
  public String get() {
    String fromContext = DataStreamsServiceName.current();
    if (fromContext != null) {
      return fromContext.isEmpty() ? null : fromContext;
    }
    return used ? super.get() : null;
  }

  @Override
  public void set(String value) {
    if (!used) {
      used = true;
    }
    super.set(value);
  }

  @Override
  protected String childValue(String parentValue) {
    // Runs on the creating thread. A thread that only read the name has an empty entry, which
    // needs no stack check.
    if (parentValue == null) {
      return null;
    }
    return createdByExecutor() ? null : parentValue;
  }

  /**
   * Whether the thread being created is a JDK pool worker. Matches the constructors that create
   * pool threads, not just any pool frame: a Kafka Connect task itself runs on a pool thread, and
   * threads it starts must still inherit its name.
   */
  private static boolean createdByExecutor() {
    for (StackTraceElement frame : new Throwable().getStackTrace()) {
      if ("<init>".equals(frame.getMethodName())) {
        String className = frame.getClassName();
        if (className.equals("java.util.concurrent.ThreadPoolExecutor$Worker")
            || className.equals("java.util.concurrent.ForkJoinWorkerThread")) {
          return true;
        }
      }
    }
    return false;
  }
}
