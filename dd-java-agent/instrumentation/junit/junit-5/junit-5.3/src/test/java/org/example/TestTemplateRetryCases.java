package org.example;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

public class TestTemplateRetryCases {
  public static int methodExecutions;
  public static int templateExecutions;
  public static int dynamicExecutions;
  public static int displayNameCalls;

  private static final Object ARGUMENT =
      new Object() {
        @Override
        public String toString() {
          return "label-" + ++displayNameCalls;
        }
      };

  @Test
  void ordinary() {
    assertTrue(++methodExecutions > 2);
  }

  static List<Object> arguments() {
    return Collections.singletonList(ARGUMENT);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("arguments")
  void parameterized(Object value) {
    assertSame(ARGUMENT, value);
    assertTrue(++templateExecutions > 2);
  }

  @TestFactory
  List<DynamicTest> factory() {
    return Collections.singletonList(
        DynamicTest.dynamicTest("dynamic", () -> assertTrue(++dynamicExecutions > 2)));
  }
}
