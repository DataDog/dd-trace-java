package datadog.config;

/**
 * Thrown when a key is read against its {@linkplain Lifecycle lifecycle}: a runtime key read from
 * build-time code, or a key bound with two different lifecycles.
 */
public final class ConfigLifecycleException extends RuntimeException {
  /**
   * Creates an exception.
   *
   * @param message the message, which names the key and tells how to fix the binding
   */
  public ConfigLifecycleException(String message) {
    super(message);
  }
}
