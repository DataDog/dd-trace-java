package datadog.trace.civisibility.ci;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tabletest.junit.TableTest;

class CIInfoTest {

  // POSIX-specific paths; the trailing separator case below uses a real platform path
  @TableTest({
    "scenario       | workspacePath | sanitizedPath",
    "null workspace |               |              ",
    "root           | /             | /            ",
    "path           | /repo/path    | /repo/path   "
  })
  void testCiWorkspaceIsCorrectlySanitized(String workspacePath, String sanitizedPath) {
    assertEquals(sanitizedPath, buildCiWorkspace(workspacePath));
  }

  @Test
  void testTrailingSeparatorIsRemovedFromExistingWorkspace(@TempDir Path workspace)
      throws IOException {
    String realWorkspace = workspace.toRealPath().toString();

    assertEquals(realWorkspace, buildCiWorkspace(realWorkspace + File.separator));
  }

  private static String buildCiWorkspace(String workspacePath) {
    CIInfo.Builder builder = CIInfo.builder(null);
    builder.ciWorkspace(workspacePath);
    return builder.build().getCiWorkspace();
  }
}
