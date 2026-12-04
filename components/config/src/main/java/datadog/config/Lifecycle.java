package datadog.config;

/**
 * When a key may be read. A {@linkplain Config config} built for the native image builder only
 * reads build-time keys, and the image keeps the values they had when it was built.
 */
public enum Lifecycle {
  /**
   * A key the agent may decide on before the application runs, such as whether to apply an
   * instrumentation. A native image freezes its value at build time.
   */
  BUILD_TIME,
  /** A key read while the application runs. */
  RUNTIME
}
