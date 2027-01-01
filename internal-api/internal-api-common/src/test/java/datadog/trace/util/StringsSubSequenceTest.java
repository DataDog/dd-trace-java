package datadog.trace.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

/**
 * {@link Strings#subSequence} delegates to {@link SubSequence}, which has its own tests.
 */
class StringsSubSequenceTest {
  private static final String STR = "abcdefghij";

  @Test
  void range() {
    assertEquals(SubSequence.of(STR, 2, 7), Strings.subSequence(STR, 2, 7));
  }

  @Test
  void suffix() {
    assertEquals(SubSequence.of(STR, 3), Strings.subSequence(STR, 3));
  }
}
