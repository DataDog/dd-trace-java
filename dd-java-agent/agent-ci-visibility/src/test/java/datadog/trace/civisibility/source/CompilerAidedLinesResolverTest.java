package datadog.trace.civisibility.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import datadog.compiler.annotations.SourceLines;
import datadog.trace.civisibility.source.LinesResolver.Lines;
import java.lang.reflect.Method;
import org.tabletest.junit.Scenario;
import org.tabletest.junit.TableTest;

class CompilerAidedLinesResolverTest {
  @TableTest({
    "scenario                           | expectedValid | expectedStart | expectedFinish",
    "methodWithNoLinesInfoInjected      | false         | -1            | -1            ",
    "methodWithLinesInfoInjected        | true          | 10            | 20            ",
    "methodWithUnknownLinesInfoInjected | false         | -1            | -1            "
  })
  void testSourceInfoRetrievalForMethod(
      @Scenario String methodName,
      boolean expectedValid,
      int expectedStart,
      int expectedFinish
  ) throws NoSuchMethodException {
    CompilerAidedLinesResolver resolver = new CompilerAidedLinesResolver();
    Method method = TestClass.class.getDeclaredMethod(methodName);
    // when
    Lines lines = resolver.getMethodLines(method);
    // then
    assertLines(expectedValid, expectedStart, expectedFinish, lines);
  }

  @TableTest({
    "scenario                          | expectedValid | expectedStart | expectedFinish",
    "ClassWithNoLinesInfoInjected      | false         | -1            | -1            ",
    "ClassWithLinesInfoInjected        | true          | 10            | 20            ",
    "ClassWithUnknownLinesInfoInjected | false         | -1            | -1            "
  })
  void testSourceInfoRetrievalForClass(
      @Scenario String className,
      boolean expectedValid,
      int expectedStart,
      int expectedFinish
  ) throws ClassNotFoundException {
    CompilerAidedLinesResolver resolver = new CompilerAidedLinesResolver();
    Class<?> classTested = nestedClass(className);
    // when
    Lines lines = resolver.getClassLines(classTested);
    // then
    assertLines(expectedValid, expectedStart, expectedFinish, lines);
  }

  private static Class<?> nestedClass(String simpleName) throws ClassNotFoundException {
    return Class.forName(CompilerAidedLinesResolverTest.class.getName() + "$" + simpleName);
  }

  private static void assertLines(
      boolean expectedValid,
      int expectedStart,
      int expectedFinish,
      Lines lines
  ) {
    assertEquals(expectedValid, lines.isValid());
    if (lines.isValid()) {
      assertEquals(expectedStart, lines.getStartLineNumber());
      assertEquals(expectedFinish, lines.getEndLineNumber());
    }
  }

  private static final class TestClass {
    void methodWithNoLinesInfoInjected() {}

    @SourceLines(start = 10, end = 20)
    void methodWithLinesInfoInjected() {}

    @SourceLines(start = -1, end = -1)
    void methodWithUnknownLinesInfoInjected() {}
  }

  private static final class ClassWithNoLinesInfoInjected {
  }

  @SourceLines(start = 10, end = 20)
  private static final class ClassWithLinesInfoInjected {
  }

  @SourceLines(start = -1, end = -1)
  private static final class ClassWithUnknownLinesInfoInjected {
  }
}
