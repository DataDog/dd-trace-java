package datadog.trace.civisibility.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.civisibility.config.api.dto.request.TracerEnvironment;
import org.tabletest.junit.TableTest;

class TracerEnvironmentTest {

  @TableTest({
    "scenario          | branch | tag     | environmentBranch",
    "branch and tag    | main   | v.1.0.0 | main             ",
    "branch only       | main   |         | main             ",
    "tag only          |        | v.1.0.0 | v.1.0.0          ",
    "no branch, no tag |        |         |                  "
  })
  void testFallbackToTagOnNoBranch(String branch, String tag, String environmentBranch) {
    // setup
    TracerEnvironment.Builder builder = TracerEnvironment.builder();
    TracerEnvironment environment = builder.branch(branch).tag(tag).build();

    // expect
    assertEquals(environmentBranch, environment.getBranch());
  }
}
