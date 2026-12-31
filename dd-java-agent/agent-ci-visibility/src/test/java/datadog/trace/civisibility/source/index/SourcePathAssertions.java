package datadog.trace.civisibility.source.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.Collection;

/**
 * Assertions shared by the source path resolution tests.
 */
final class SourcePathAssertions {
  private SourcePathAssertions() {
  }

  /**
   * Asserts that {@code actual} holds exactly one path, equal to {@code expected}.
   */
  static void assertSinglePath(String expected, Collection<String> actual) {
    assertEquals(1, actual.size());
    assertEquals(expected, actual.iterator().next());
  }
}
