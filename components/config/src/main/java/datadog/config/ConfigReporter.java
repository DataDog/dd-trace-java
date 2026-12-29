package datadog.config;

import javax.annotation.Nullable;

/** Receives configuration telemetry: the candidate values of each key and the value in use. */
public interface ConfigReporter {
  /** A reporter that ignores every report. */
  ConfigReporter NO_OP =
      new ConfigReporter() {
        @Override
        public void report(
            String name,
            @Nullable Object value,
            ConfigOrigin origin,
            int seqId,
            @Nullable String configId,
            boolean sensitive) {}
      };

  /**
   * Reports a value of a key.
   *
   * @param name the declaration name of the key
   * @param value the value, or {@code null}
   * @param origin where the value comes from
   * @param seqId the sequence id of the report, growing with the precedence of the value
   * @param configId the stable configuration id of the source, or {@code null}
   * @param sensitive {@code true} if sensitive, {@code false} otherwise
   */
  void report(
      String name,
      @Nullable Object value,
      ConfigOrigin origin,
      int seqId,
      @Nullable String configId,
      boolean sensitive);
}
