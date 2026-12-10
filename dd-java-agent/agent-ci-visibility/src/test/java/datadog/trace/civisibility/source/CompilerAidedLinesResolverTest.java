package datadog.trace.civisibility.source;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.compiler.annotations.SourceLines;
import datadog.trace.civisibility.source.LinesResolver.Lines;
import java.lang.reflect.Method;
import org.tabletest.junit.TableTest;

class CompilerAidedLinesResolverTest {

  @TableTest({
    "scenario                           | methodName                         | expectedValid | expectedStart | expectedFinish",
    "methodWithNoLinesInfoInjected      | methodWithNoLinesInfoInjected      | false         | -1            | -1            ",
    "methodWithLinesInfoInjected        | methodWithLinesInfoInjected        | true          | 10            | 20            ",
    "methodWithUnknownLinesInfoInjected | methodWithUnknownLinesInfoInjected | false         | -1            | -1            "
  })
  void testSourceInfoRetrievalForMethod(
      String methodName, boolean expectedValid, int expectedStart, int expectedFinish)
      throws NoSuchMethodException {
    CompilerAidedLinesResolver resolver = new CompilerAidedLinesResolver();
    Method method = TestClass.class.getDeclaredMethod(methodName);

    // when
    Lines lines = resolver.getMethodLines(method);

    // then
    assertLines(expectedValid, expectedStart, expectedFinish, lines);
  }

  @TableTest({
    "scenario                          | classTested                                                                                        | expectedValid | expectedStart | expectedFinish",
    "ClassWithNoLinesInfoInjected      | datadog.trace.civisibility.source.CompilerAidedLinesResolverTest$ClassWithNoLinesInfoInjected      | false         | -1            | -1            ",
    "ClassWithLinesInfoInjected        | datadog.trace.civisibility.source.CompilerAidedLinesResolverTest$ClassWithLinesInfoInjected        | true          | 10            | 20            ",
    "ClassWithUnknownLinesInfoInjected | datadog.trace.civisibility.source.CompilerAidedLinesResolverTest$ClassWithUnknownLinesInfoInjected | false         | -1            | -1            "
  })
  void testSourceInfoRetrievalForClass(
      Class<?> classTested, boolean expectedValid, int expectedStart, int expectedFinish) {
    CompilerAidedLinesResolver resolver = new CompilerAidedLinesResolver();

    // when
    Lines lines = resolver.getClassLines(classTested);

    // then
    assertLines(expectedValid, expectedStart, expectedFinish, lines);
  }

  private static void assertLines(
      boolean expectedValid, int expectedStart, int expectedFinish, Lines lines) {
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

  private static final class ClassWithNoLinesInfoInjected {}

  @SourceLines(start = 10, end = 20)
  private static final class ClassWithLinesInfoInjected {}

  @SourceLines(start = -1, end = -1)
  private static final class ClassWithUnknownLinesInfoInjected {}
}
