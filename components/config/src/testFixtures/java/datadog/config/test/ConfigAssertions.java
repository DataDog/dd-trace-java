package datadog.config.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import datadog.config.ConfigLifecycleException;
import org.junit.jupiter.api.function.Executable;

/** Assertions on the errors that config groups raise. */
public final class ConfigAssertions {
  private ConfigAssertions() {}

  /**
   * Asserts that a read fails because it reads a runtime key from build-time code.
   *
   * @param binding the accessor that binds the key, such as {@code ExampleConfig.timeout()}
   * @param key the declaration name of the key, such as {@code DD_SITE}
   * @param read the read
   */
  public static void assertRuntimeKeyAtBuildTime(String binding, String key, Executable read) {
    ConfigLifecycleException exception = assertThrows(ConfigLifecycleException.class, read);
    assertEquals(
        binding
            + " reads "
            + key
            + ", a runtime setting, from build-time code. "
            + "Either declare it BUILD_TIME, or read it at runtime instead.",
        exception.getMessage());
  }
}
