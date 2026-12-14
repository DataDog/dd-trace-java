package org.example;

import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

public class TestTemplateRetryCases {
  public static final int ATTEMPTS_TO_PASS = 3;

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
    assertTrue(++methodExecutions >= ATTEMPTS_TO_PASS);
  }

  static List<Object> arguments() {
    return singletonList(ARGUMENT);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("arguments")
  void parameterized(Object value) {
    assertSame(ARGUMENT, value);
    assertTrue(++templateExecutions >= ATTEMPTS_TO_PASS);
  }

  @TestFactory
  List<DynamicTest> factory() {
    return singletonList(
        DynamicTest.dynamicTest(
            "dynamic", () -> assertTrue(++dynamicExecutions >= ATTEMPTS_TO_PASS)));
  }
}
