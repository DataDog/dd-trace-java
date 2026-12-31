package datadog.trace.civisibility.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import datadog.compiler.annotations.SourcePath;
import java.util.Collection;
import java.util.List;
import org.tabletest.junit.Scenario;
import org.tabletest.junit.TableTest;

class CompilerAidedSourcePathResolverTest {
  private static final String REPO_ROOT = "/repo/root";
  private static final String SOURCE_PATH_VALUE =
      "/repo/root/path/to/AClassWithSourceInfoInjected.java";
  private static final String SOURCE_PATH_OUTSIDE_REPO_VALUE =
      "/outside/path/to/AClassWithSourceInfoInjected.java";

  @TableTest({
    "scenario                          | expectedPath                               ",
    "AClassWithNoSourceInfoInjected    | []                                         ",
    "AClassWithSourceInfoInjected      | [path/to/AClassWithSourceInfoInjected.java]",
    "AClassWithSourceOutsideRepository | []                                         "
  })
  void testSourceInfoRetrieval(@Scenario String className, List<String> expectedPath)
      throws ClassNotFoundException {
    CompilerAidedSourcePathResolver sourcePathResolver =
        new CompilerAidedSourcePathResolver(REPO_ROOT);
    Class<?> clazz =
        Class.forName(CompilerAidedSourcePathResolverTest.class.getName() + "$" + className);
    // when
    Collection<String> path = sourcePathResolver.getSourcePaths(clazz);
    // then
    assertEquals(expectedPath.size(), path.size());
    assertTrue(path.containsAll(expectedPath));
  }

  private static final class AClassWithNoSourceInfoInjected {
  }

  @SourcePath(SOURCE_PATH_VALUE)
  private static final class AClassWithSourceInfoInjected {
  }

  @SourcePath(SOURCE_PATH_OUTSIDE_REPO_VALUE)
  private static final class AClassWithSourceOutsideRepository {
  }
}
