package datadog.trace.util.stacktrace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.condition.JRE.JAVA_9;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;

public class StackWalkerFactoryTest {

  @Test
  @EnabledForJreRange(min = JAVA_9)
  public void fallsBackToDefaultWithoutJdk9Walker() {
    StackWalker stackWalker = StackWalkerFactory.INSTANCE;

    assertEquals(DefaultStackWalker.class, stackWalker.getClass());
    assertTrue(stackWalker.isEnabled());
  }
}
