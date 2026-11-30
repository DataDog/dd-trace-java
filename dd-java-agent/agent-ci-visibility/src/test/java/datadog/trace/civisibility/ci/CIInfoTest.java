package datadog.trace.civisibility.ci;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.tabletest.junit.TableTest;

class CIInfoTest {

  @TableTest({
    "scenario               | workspacePath | sanitizedPath",
    "null workspace         |               |              ",
    "root                   | /             | /            ",
    "path                   | /repo/path    | /repo/path   ",
    "trailing slash removed | /repo/path/   | /repo/path   "
  })
  void testCiWorkspaceIsCorrectlySanitized(String workspacePath, String sanitizedPath) {
    CIInfo.Builder builder = CIInfo.builder(null);
    builder.ciWorkspace(workspacePath);
    CIInfo info = builder.build();

    assertEquals(sanitizedPath, info.getCiWorkspace());
  }
}
