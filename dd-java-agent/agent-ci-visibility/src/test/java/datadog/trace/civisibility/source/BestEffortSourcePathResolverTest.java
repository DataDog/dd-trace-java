package datadog.trace.civisibility.source;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;

class BestEffortSourcePathResolverTest {

  private static final String RESOURCE_PATH = "test.feature";

  private final SourcePathResolver delegate = mock(SourcePathResolver.class);
  private final SourcePathResolver secondDelegate = mock(SourcePathResolver.class);
  private final BestEffortSourcePathResolver resolver =
      new BestEffortSourcePathResolver(delegate, secondDelegate);

  @Test
  void testGetSourcePathsFromFirstDelegate() {
    List<String> expectedPaths = singletonList("source/path/TestClass.java");

    when(delegate.getSourcePaths(TestClass.class)).thenReturn(expectedPaths);
    when(secondDelegate.getSourcePaths(TestClass.class)).thenReturn(emptyList());

    // when
    Collection<String> paths = resolver.getSourcePaths(TestClass.class);

    // then
    assertEquals(expectedPaths, paths);
  }

  @Test
  void testGetSourcePathsFromSecondDelegateWhenFirstReturnsEmpty() {
    List<String> expectedPaths = asList("debug/path/TestClass.java", "release/path/TestClass.java");

    when(delegate.getSourcePaths(TestClass.class)).thenReturn(emptyList());
    when(secondDelegate.getSourcePaths(TestClass.class)).thenReturn(expectedPaths);

    // when
    Collection<String> paths = resolver.getSourcePaths(TestClass.class);

    // then
    assertEquals(expectedPaths, paths);
  }

  @Test
  void testFailedToGetSourcePathsFromBothDelegates() {
    when(delegate.getSourcePaths(TestClass.class)).thenReturn(emptyList());
    when(secondDelegate.getSourcePaths(TestClass.class)).thenReturn(emptyList());

    // when
    Collection<String> paths = resolver.getSourcePaths(TestClass.class);

    // then
    assertTrue(paths.isEmpty());
  }

  @Test
  void testGetResourcePathsFromSecondDelegateWhenFirstReturnsEmpty() {
    List<String> expectedPaths = singletonList("src/test/resources/test.feature");

    when(delegate.getResourcePaths(RESOURCE_PATH)).thenReturn(emptyList());
    when(secondDelegate.getResourcePaths(RESOURCE_PATH)).thenReturn(expectedPaths);

    // when
    Collection<String> paths = resolver.getResourcePaths(RESOURCE_PATH);

    // then
    assertEquals(expectedPaths, paths);
  }

  @Test
  void testFailedToGetResourcePathsFromBothDelegates() {
    when(delegate.getResourcePaths(RESOURCE_PATH)).thenReturn(emptyList());
    when(secondDelegate.getResourcePaths(RESOURCE_PATH)).thenReturn(emptyList());

    // when
    Collection<String> paths = resolver.getResourcePaths(RESOURCE_PATH);

    // then
    assertNotNull(paths);
    assertTrue(paths.isEmpty());
  }

  private static final class TestClass {}
}
