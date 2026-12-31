package datadog.trace.civisibility.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;

class FileUtilsTest {
  @TempDir
  Path temporaryFolder;

  @Test
  void testFolderDelete() throws IOException {
    Files.createFile(temporaryFolder.resolve("childFile"));
    Files.createDirectory(temporaryFolder.resolve("childFolder"));
    Files.createDirectory(temporaryFolder.resolve("childFolder").resolve("childFile"));
    // when
    FileUtils.delete(temporaryFolder);
    // then
    assertFalse(Files.exists(temporaryFolder));
  }

  @TableTest({
      "scenario                                     | path           | target            "
      + "| isDirectory | expectedResult",
      "null path and target                         |                |                   "
      + "| false       |               ",
      "null target                                  | workspace      |                   "
      + "| false       |               ",
      "empty target                                 | workspace      | ''                "
      + "| false       |               ",
      "missing target                               | workspace      | not-exists        "
      + "| true        |               ",
      "folder searched as file                      | workspace      | targetFolder      "
      + "| false       |               ",
      "folder in workspace                          | workspace      | targetFolder      "
      + "| true        | workspace     ",
      "file in workspace                            | workspace      | targetFile.txt    "
      + "| false       | workspace     ",
      "file searched as folder                      | workspace      | targetFile.txt    "
      + "| true        |               ",
      "folder in parent of inner workspace          | innerWorkspace | targetFolder      "
      + "| true        | workspace     ",
      "folder searched as file from inner workspace | innerWorkspace | targetFolder      "
      + "| false       |               ",
      "file searched as folder from inner workspace | innerWorkspace | targetFile.txt    "
      + "| true        |               ",
      "file in parent of inner workspace            | innerWorkspace | targetFile.txt    "
      + "| false       | workspace     ",
      "file named like folder in inner workspace    | innerWorkspace | otherTargetFolder "
      + "| true        | workspace     "
  })
  void testFindPathBackwards(String path, String target, boolean isDirectory, String expectedResult)
      throws URISyntaxException {
    // when
    Path result = FileUtils.findParentPathBackwards(resolve(path), target, isDirectory);
    // then
    assertEquals(resolve(expectedResult), result);
  }

  /**
   * Resolves a workspace token from the table to its test resource folder.
   */
  private static Path resolve(String workspaceToken) throws URISyntaxException {
    if (workspaceToken == null) {
      return null;
    }
    switch (workspaceToken) {
      case "workspace":
        return resolveResource("ci/utils/workspace");
      case "innerWorkspace":
        return resolveResource("ci/utils/workspace/innerworkspace");
      default:
        throw new IllegalArgumentException("Unknown workspace: " + workspaceToken);
    }
  }

  private static Path resolveResource(String resourceName) throws URISyntaxException {
    return Paths.get(FileUtilsTest.class.getClassLoader().getResource(resourceName).toURI());
  }
}
