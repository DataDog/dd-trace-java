package datadog.trace.core.datastreams;

/**
 * The Data Streams service name override of the current thread. Threads created while it is set
 * inherit it, so threads a Kafka Connect task starts report under the task's connector.
 *
 * <p>{@link ThreadLocal#get()} creates the thread's map even when no value was set, and every
 * thread copies the inheritable map of the thread that created it. Until some thread sets an
 * override, which only Kafka Connect does, reads return null without touching any map.
 */
final class ServiceNameOverride extends InheritableThreadLocal<String> {
  private volatile boolean used;

  @Override
  public String get() {
    return used ? super.get() : null;
  }

  @Override
  public void set(String value) {
    used = true;
    super.set(value);
  }
}
