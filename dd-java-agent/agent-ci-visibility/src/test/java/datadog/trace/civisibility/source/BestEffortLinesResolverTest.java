package datadog.trace.civisibility.source;

import static datadog.trace.civisibility.source.LinesResolver.Lines.EMPTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.trace.civisibility.source.LinesResolver.Lines;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

class BestEffortLinesResolverTest {

  private final LinesResolver delegate = mock(LinesResolver.class);
  private final LinesResolver secondDelegate = mock(LinesResolver.class);
  private final BestEffortLinesResolver resolver =
      new BestEffortLinesResolver(delegate, secondDelegate);

  @Test
  void testGetMethodSourceInfoFromDelegate() throws NoSuchMethodException {
    Method testMethod = TestClass.class.getDeclaredMethod("testMethod");
    Lines expectedLines = new Lines(42, 43);

    when(delegate.getMethodLines(testMethod)).thenReturn(expectedLines);
    when(secondDelegate.getMethodLines(testMethod)).thenReturn(EMPTY);

    // when
    Lines methodLines = resolver.getMethodLines(testMethod);

    // then
    assertEquals(expectedLines, methodLines);
  }

  @Test
  void testGetClassSourceInfoFromDelegate() {
    Lines expectedLines = new Lines(42, 43);

    when(delegate.getClassLines(TestClass.class)).thenReturn(expectedLines);
    when(secondDelegate.getClassLines(TestClass.class)).thenReturn(EMPTY);

    // when
    Lines classLines = resolver.getClassLines(TestClass.class);

    // then
    assertEquals(expectedLines, classLines);
  }

  @Test
  void testGetMethodSourceInfoFromSecondDelegate() throws NoSuchMethodException {
    Method testMethod = TestClass.class.getDeclaredMethod("testMethod");
    Lines expectedLines = new Lines(42, 43);

    when(delegate.getMethodLines(testMethod)).thenReturn(EMPTY);
    when(secondDelegate.getMethodLines(testMethod)).thenReturn(expectedLines);

    // when
    Lines methodLines = resolver.getMethodLines(testMethod);

    // then
    assertEquals(expectedLines, methodLines);
  }

  @Test
  void testGetClassSourceInfoFromSecondDelegate() {
    Lines expectedLines = new Lines(42, 43);

    when(delegate.getClassLines(TestClass.class)).thenReturn(EMPTY);
    when(secondDelegate.getClassLines(TestClass.class)).thenReturn(expectedLines);

    // when
    Lines classLines = resolver.getClassLines(TestClass.class);

    // then
    assertEquals(expectedLines, classLines);
  }

  @Test
  void testFailedToGetMethodInfoFromBothDelegates() throws NoSuchMethodException {
    Method testMethod = TestClass.class.getDeclaredMethod("testMethod");

    when(delegate.getMethodLines(testMethod)).thenReturn(EMPTY);
    when(secondDelegate.getMethodLines(testMethod)).thenReturn(EMPTY);

    // when
    Lines methodLines = resolver.getMethodLines(testMethod);

    // then
    assertEquals(EMPTY, methodLines);
  }

  @Test
  void testFailedToGetClassInfoFromBothDelegates() {
    when(delegate.getClassLines(TestClass.class)).thenReturn(EMPTY);
    when(secondDelegate.getClassLines(TestClass.class)).thenReturn(EMPTY);

    // when
    Lines classLines = resolver.getClassLines(TestClass.class);

    // then
    assertEquals(EMPTY, classLines);
  }

  private static final class TestClass {
    void testMethod() {}
  }
}
